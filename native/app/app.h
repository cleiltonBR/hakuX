/*
 * hakuX native core, app front end (libhakuxcore.so): SDL3 window and input,
 * the core on its own thread, and the HLE GPU's frames presented (through
 * its Vulkan swapchain).
 * Independent of xemu: it talks to native/core and the HLE GPU's display only.
 */
#ifndef NATIVE_APP_APP_H
#define NATIVE_APP_APP_H

#include "native/core/nc.h"
#include "hw/xbox/hle/vk/swapchain.h"   /* HlePostFx, for nc_present_set_postfx */

#ifdef __cplusplus
extern "C" {
#endif

struct ANativeWindow;

/* present.c — on the window's thread. */
bool nc_present_init(void);
/* Once per display refresh: the newest frame (or the last one) letterboxed
 * into win, waiting for the panel; false when nothing could be presented
 * (the HLE GPU not up yet, no window). */
bool nc_present_frame(struct ANativeWindow *win);
/* The picture's shape on screen: the frame's own (auto: 4:3 for 640x480),
 * 4:3, 16:9 (a widescreen title's anamorphic 640x480), or the whole window. */
enum { NC_ASPECT_AUTO, NC_ASPECT_4_3, NC_ASPECT_16_9, NC_ASPECT_STRETCH };
void nc_present_set_aspect(int mode);
/* The console is set to widescreen: auto shows a 4:3-sized frame as 16:9
 * (a widescreen title renders anamorphic into it). */
void nc_present_set_widescreen(bool on);
/* FXAA over each frame before it's scaled to the window. */
void nc_present_set_fxaa(bool on);
/* A frame smaller than its place in the window: scaled up bilinearly, or by
 * Snapdragon Game Super Resolution (a larger one is always averaged down). */
enum { NC_UPSCALE_BILINEAR, NC_UPSCALE_SGSR, NC_UPSCALE_FSR };   /* swapchain.h HLE_UPSCALE_*'s */
void nc_present_set_upscale(int mode);
/* RCAS (FSR's Contrast Adaptive Sharpening), as the final pass after any
 * scaling filter; intensity 0.0-2.0, higher = sharper. */
void nc_present_set_cas(bool on);
void nc_present_set_cas_sharpness(float intensity);
/* NVIDIA Image Scaling: independent toggle and SDK sharpness, 0-100%. */
void nc_present_set_nis(bool on, float sharpness);
/* ReShade-style post-processing (swapchain.h HlePostFx): the whole struct
 * at once, from the quick menu's JNI setter and the postfx_*= launch args. */
void nc_present_set_postfx(const HlePostFx *postfx);
/* The master switch of the post chain (native and ReShade runtime alike). */
bool nc_present_postfx_master(void);
/* A ReShade runtime change (technique/uniform/reset): force a redraw
 * of even a static frame, through the unchanged-key generation. */
void nc_present_note_reshade_change(void);
/* Lossless Scaling shader resources and generation tuning, loaded once Vulkan is ready. */
void nc_present_set_lsfg(const char *path, int multiplier, bool performance, int flow_scale);
/* Frames the title presented per second over the last half second, their
 * average interval, and the last one's (ms). */
void nc_present_stats(float *fps, float *avg_ms, float *last_ms);
/* NIS diagnostics for the debug overlay: ready/enabled/executed/reason/dimensions/path. */
void nc_present_nis_status(int status[14]);
/* A title frame has been on screen (any thread). */
bool nc_present_shown(void);

/* vklayer.c — debug.hakux.vkvalidation=1: the Khronos validation layer in
 * front of the custom driver, its vkGetInstanceProcAddr returned in place of
 * the driver's (drv_gipa as it is otherwise, or without the layer). */
void *nc_vk_layers(void *drv_gipa);
/* vkdriver.c — "<driver dir>|<library>|<hook library dir>": the custom
 * Vulkan driver (Turnip) loaded through adrenotools and handed to the HLE
 * GPU (the system driver when it fails, or the build has no adrenotools). */
void nc_vk_driver_load(const char *spec);
/* The kgsl priority the loaded driver's draw contexts got (1 the highest,
 * 15 the lowest), 0 when none was set (no custom driver, not Turnip, or the
 * system driver after a failed load: the kernel's default, 8). */
int nc_vk_driver_kgsl_priority(void);

/* vsync.c — the panel's vsyncs to the emulated display's vblank clock. */
void nc_vsync_start(void);

#ifdef __cplusplus
}
#endif

#endif
