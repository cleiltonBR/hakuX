/*
 * hakuX native core, app front end — presenting the HLE GPU's front image.
 *
 * Once per display refresh the window's thread hands its Android window to
 * the HLE GPU's presenter (hw/xbox/hle/vk/swapchain.h), which draws the
 * front frame into it through a Vulkan swapchain: here, the frame's place in
 * the window (letterboxed to the chosen shape) and the anti-aliasing chosen
 * (nc_present_set_fxaa, nc_present_set_upscale).
 */
#include "native/app/app.h"
#include "native/dev/dev.h"
#include "hw/xbox/hle/vk/display.h"
#include "hw/xbox/hle/vk/swapchain.h"
#include "hw/xbox/hle/vk/vkdev.h"
#include "hw/xbox/hle/vk/lsfg_native.h"

#include <string.h>
#include <stdlib.h>
#include <sys/system_properties.h>
#include "hw/xbox/hle/prop.h"
#include <time.h>
#include <stdatomic.h>

static int g_aspect = NC_ASPECT_AUTO;
static bool g_widescreen;
static bool g_fxaa;
static int g_upscale = NC_UPSCALE_BILINEAR;
static bool g_cas;
static float g_cas_sharpness = 0.2f;
static HlePostFx g_postfx;      /* ReShade-style post-processing (swapchain.h) */
static _Atomic uint32_t g_postfx_gen; /* ++ on every postfx setter call: forces a redraw */
static _Atomic bool g_nis;
static _Atomic float g_nis_sharpness = 0.5f;
static char *g_lsfg_dll_path;
static int g_lsfg_multiplier = 2, g_lsfg_flow_scale = 100;
static bool g_lsfg_performance, g_lsfg_load_attempted;
static bool g_shown;

/* Frame rate from the HLE GPU's presented frames. */
static uint64_t g_win_presented, g_win_start_ns, g_last_present_ns, g_seen_presented;
static float g_fps, g_avg_ms, g_last_ms;

/* debug.hakux.present, for comparisons on the device (read every 64
 * refreshes): "fxaa" / "nofxaa", "sgsr" / "fsr" / "bilinear" (the upscaling),
 * "noaverage" (a larger frame sampled bilinearly); otherwise the settings. */
static struct {
    int fxaa, upscale;      /* -1: the setting's */
    bool average;
} g_dbg = {-1, -1, true};

bool nc_present_init(void)
{
    hle_disp_gamma_by_consumer(true); /* before the core starts: frames come without it */
    nc_log("hakuX-app", "present: Vulkan; FXAA %s, upscaling %s", g_fxaa ? "on" : "off",
           g_upscale == NC_UPSCALE_SGSR ? "SGSR" : g_upscale == NC_UPSCALE_FSR ? "FSR 1.0" : "bilinear");
    return true;
}

void nc_present_set_fxaa(bool on)
{
    g_fxaa = on;
}

void nc_present_set_upscale(int mode)
{
    g_upscale = mode;
}

void nc_present_set_cas(bool on)
{
    g_cas = on;
}

/* The UI's CAS intensity (0.0-2.0, higher = sharper; the slider's stored
 * value, default 1.8). The RCAS shader takes stops: exp2f(-sharpness), so
 * the stored intensity is inverted here, once, at the only entry point
 * (JNI live updates and the cas_sharpness= launch argument both come
 * through this setter). Internal sharpness 0.2 keeps the previous
 * default's 87% strength. */
void nc_present_set_cas_sharpness(float intensity)
{
    if (intensity < 0.0f) intensity = 0.0f;
    if (intensity > 2.0f) intensity = 2.0f;
    g_cas_sharpness = 2.0f - intensity;
}

void nc_present_set_nis(bool on, float sharpness)
{
    if (sharpness < 0.0f) sharpness = 0.0f;
    if (sharpness > 1.0f) sharpness = 1.0f;
    /* Publish sharpness before enabling NIS; the render thread acquires
     * the enable flag before reading the associated runtime setting. */
    atomic_store_explicit(&g_nis_sharpness, sharpness, memory_order_relaxed);
    atomic_store_explicit(&g_nis, on, memory_order_release);
}

/* ReShade-style post-processing: the whole struct at once, from the
 * quick menu's JNI setter and the postfx_*= launch arguments. Clamping
 * lives in hle_present_set_postfx. The generation counter goes into the
 * unchanged-key (bits 48-63): any postfx change redraws even a static
 * frame, so a slider move shows immediately. */
void nc_present_set_postfx(const HlePostFx *postfx)
{
    if (!postfx) return;
    g_postfx = *postfx;
    hle_present_set_postfx(&g_postfx);
    atomic_fetch_add_explicit(&g_postfx_gen, 1, memory_order_relaxed);
}

/* The master switch of the native post chain (also the master switch
 * for the ReShade FX runtime: the runtime only renders while this is
 * on; while it is off the native chain is off too). */
bool nc_present_postfx_master(void)
{
    return g_postfx.enabled;
}

/* A ReShade runtime change (technique on/off, uniform move, reset)
 * must redraw even a static frame, like any native postfx change:
 * it goes through the same generation counter in the unchanged-key
 * (bits 48-63). */
void nc_present_note_reshade_change(void)
{
    atomic_fetch_add_explicit(&g_postfx_gen, 1, memory_order_relaxed);
}

void nc_present_set_lsfg(const char *path, int multiplier, bool performance, int flow_scale)
{
    free(g_lsfg_dll_path);
    g_lsfg_dll_path = path && path[0] ? strdup(path) : NULL;
    g_lsfg_multiplier = multiplier < 2 ? 2 : multiplier > 4 ? 4 : multiplier;
    g_lsfg_performance = performance;
    g_lsfg_flow_scale = flow_scale < 25 ? 25 : flow_scale > 100 ? 100 : flow_scale;
    hle_present_set_lsfg(g_lsfg_multiplier, g_lsfg_performance, g_lsfg_flow_scale);
    g_lsfg_load_attempted = false;
}

static void lsfg_load_when_vulkan_ready(void)
{
    if (g_lsfg_load_attempted || !g_lsfg_dll_path || !hle_vk_ready()) return;
    g_lsfg_load_attempted = true;
    char error[256] = {0};
    const bool fp16_available = g_hvk.caps.lsfg_fp16;
    const int ok = hle_lsfg_load_shaders(g_lsfg_dll_path, fp16_available ? 1 : 0,
                                         g_lsfg_performance && fp16_available ? 1 : 0,
                                         error, sizeof(error));
    if (ok) {
        nc_log("hakuX-lsfg", "Lossless.dll loaded: %d SPIR-V modules, FP16 %s, multiplier %dx, performance %s, flow scale %d%%",
               hle_lsfg_shader_count(), fp16_available && g_lsfg_performance ? "selected" : "not selected",
               g_lsfg_multiplier, g_lsfg_performance ? "on" : "off", g_lsfg_flow_scale);
    } else {
        nc_log("hakuX-lsfg", "Lossless.dll shader load failed: %s; normal presentation remains active", error);
    }
}

void nc_present_set_aspect(int mode)
{
    g_aspect = mode;
}

void nc_present_set_widescreen(bool on)
{
    g_widescreen = on;
}

static uint64_t now_ns(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void count_frames(void)
{
    const uint64_t now = now_ns();
    const uint64_t presented = hle_disp_stats().presented;
    if (!g_win_start_ns) {
        g_win_start_ns = now;
        g_win_presented = g_seen_presented = presented;
        return;
    }
    if (presented > g_seen_presented) {
        if (g_last_present_ns) {
            g_last_ms = (float)(now - g_last_present_ns) / 1e6f / (float)(presented - g_seen_presented);
        }
        g_last_present_ns = now;
        g_seen_presented = presented;
    }
    if (now - g_win_start_ns >= 500000000ull) {
        const uint64_t n = presented - g_win_presented;
        const float ms = (float)(now - g_win_start_ns) / 1e6f;
        g_fps = (float)n * 1000.0f / ms;
        g_avg_ms = n ? ms / (float)n : 0.0f;
        g_win_start_ns = now;
        g_win_presented = presented;
    }
}

void nc_present_stats(float *fps, float *avg_ms, float *last_ms)
{
    *fps = g_fps;
    *avg_ms = g_avg_ms;
    *last_ms = g_last_ms;
}

void nc_present_nis_status(int status[14])
{
    hle_present_nis_status(status);
}

bool nc_present_shown(void)
{
    return __atomic_load_n(&g_shown, __ATOMIC_RELAXED);
}

static void debug_poll(void)
{
    static unsigned n;
    if (n++ % 64) {
        return;
    }
    char v[PROP_VALUE_MAX] = "";
    hle_prop_get("debug.hakux.present", v);
    g_dbg.fxaa = strstr(v, "nofxaa") ? 0 : strstr(v, "fxaa") ? 1 : -1;
    g_dbg.upscale = strstr(v, "fsr") ? NC_UPSCALE_FSR :
                     strstr(v, "sgsr") ? NC_UPSCALE_SGSR : strstr(v, "bilinear") ? NC_UPSCALE_BILINEAR : -1;
    g_dbg.average = !strstr(v, "noaverage");
}

/* The frame's half size in the window (clip space): letterboxed to the
 * chosen shape, the frame's own (4:3 for 640x480), 4:3, 16:9, or the
 * window's (stretched). */
static void place(uint32_t fw, uint32_t fh, uint32_t ww, uint32_t wh, float *sx, float *sy)
{
    const float wa = (float)ww / (float)wh;
    float fa = (float)fw / (float)fh;
    switch (g_aspect) {
    case NC_ASPECT_4_3:
        fa = 4.0f / 3.0f;
        break;
    case NC_ASPECT_16_9:
        fa = 16.0f / 9.0f;
        break;
    case NC_ASPECT_STRETCH:
        fa = wa;
        break;
    default:
        /* A standard-definition frame (640x480, 720x480: under 16:10) from a
         * console set to widescreen is anamorphic 16:9. */
        if (g_widescreen && fa < 1.6f) {
            fa = 16.0f / 9.0f;
        }
        break;
    }
    *sx = *sy = 1.0f;
    if (wa > fa) {
        *sx = fa / wa;
    } else {
        *sy = wa / fa;
    }
}

/* With nothing new to show, the refresh goes by: the panel keeps the image,
 * and the loop waits for the next vsync, as acquiring an image paced it. */
static void wait_next_vsync(void)
{
    const uint64_t now = now_ns(), next = nc_dev_nv2a_next_vsync(now);
    const uint64_t until = next ? next + 500000ull : now + 4000000ull;
    const struct timespec ts = {(time_t)(until / 1000000000ull), (long)(until % 1000000000ull)};
    clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL);
}

bool nc_present_frame(struct ANativeWindow *win)
{
    count_frames();
    debug_poll();
    /* Snapshot runtime NIS controls once per frame. nativeSetNis can run
     * concurrently from Android's UI thread. */
    const bool nis = atomic_load_explicit(&g_nis, memory_order_acquire);
    const float nis_sharpness = atomic_load_explicit(&g_nis_sharpness, memory_order_relaxed);
    const bool fxaa = g_dbg.fxaa < 0 ? g_fxaa : g_dbg.fxaa != 0;
    const int upscale = g_dbg.upscale < 0 ? g_upscale : g_dbg.upscale;
    /* what places and filters the frame, beside it and the window */
    const uint64_t key = (uint64_t)fxaa | (uint64_t)upscale << 1 | (uint64_t)g_dbg.average << 4 |
                         (uint64_t)g_widescreen << 5 | (uint64_t)(uint32_t)g_aspect << 8 |
                         (uint64_t)g_cas << 16 | (uint64_t)(uint32_t)(g_cas_sharpness * 1000.0f) << 17 |
                         (uint64_t)nis << 30 | (uint64_t)(uint32_t)(nis_sharpness * 1000.0f) << 31 |
                         (uint64_t)(atomic_load_explicit(&g_postfx_gen, memory_order_relaxed) & 0xFFFF) << 48;
    if (hle_present_unchanged(win, key)) {
        nc_dev_nv2a_display_pickup(now_ns()); /* it looked: the vblank keeps clear of it */
        wait_next_vsync();
        return true;
    }
    uint32_t ww = 0, wh = 0, fw = 0, fh = 0;
    lsfg_load_when_vulkan_ready();
    if (!hle_present_begin(win, &ww, &wh)) {
        return false;
    }
    nc_dev_nv2a_display_pickup(now_ns()); /* the vblank keeps clear of it */
    float sx = 1.0f, sy = 1.0f;
    if (hle_present_frame(&fw, &fh)) {
        place(fw, fh, ww, wh, &sx, &sy);
        __atomic_store_n(&g_shown, true, __ATOMIC_RELAXED);
    }
    hle_present_end(sx, sy, fxaa, upscale, g_dbg.average, g_cas, g_cas_sharpness, nis, nis_sharpness, key);
    return true;
}
