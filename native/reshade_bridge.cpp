// HakuX-owned bridge for the vendored ReShade runtime
// (third_party/reshade, round 1).
//
// The upstream files dll_log.cpp, dll_resources.cpp and
// platform_utils_windows.cpp are Windows-only and are not vendored, but the
// subset still references a few of their symbols. They are implemented here:
//   - reshade::log::message / open_log_file -> Android logcat (tag
//     "hakuX-reshade"). The runtime logs a lot; logcat already timestamps.
//   - reshade::resources::load_data_resource -> stub returning empty data.
//     The only caller is the D3D copy pipeline (runtime.cpp), which never
//     runs on Vulkan (need_copy_pipeline is false there), but the symbol
//     must still resolve at link time.
//   - reshade::utils::play_sound_async -> no-op (no sound on screenshots).
//   - reshade::utils::execute_command -> false (no process spawning).
//   - g_reshade_base_path / g_reshade_dll_path / g_target_executable_path:
//     the base paths the runtime reads (ReShade.ini, effect cache, game
//     name for stats/screenshot paths). They start empty; the round-2
//     lifecycle code assigns them before creating the runtime.

#include <android/log.h>

#include <cstdarg>
#include <cstdio>
#include <string>
#include <filesystem>

#include "dll_log.hpp"
#include "dll_resources.hpp"
#include "ini_file.hpp"
#include "platform_utils.hpp"
#include "input.hpp"
#include "runtime.hpp"
#include "effect_codegen.hpp"

std::filesystem::path g_reshade_base_path;
std::filesystem::path g_reshade_dll_path;
std::filesystem::path g_target_executable_path;

namespace reshade::log
{
bool open_log_file(const std::filesystem::path &path, std::error_code &ec)
{
    // HakuX logs to logcat; there is no log file.
    (void)path;
    (void)ec;
    return true;
}

void message(level level, const char *format, ...)
{
    int prio = ANDROID_LOG_INFO;
    switch (level)
    {
    case level::error: prio = ANDROID_LOG_ERROR; break;
    case level::warning: prio = ANDROID_LOG_WARN; break;
    case level::info: prio = ANDROID_LOG_INFO; break;
    case level::debug: prio = ANDROID_LOG_DEBUG; break;
    }

    va_list args;
    va_start(args, format);
    char stack_buf[2048];
    va_list args_copy;
    va_copy(args_copy, args);
    const int len = std::vsnprintf(stack_buf, sizeof(stack_buf), format, args);
    va_end(args);
    if (len < 0)
    {
        va_end(args_copy);
        return;
    }
    if (static_cast<size_t>(len) < sizeof(stack_buf))
    {
        __android_log_print(prio, "hakuX-reshade", "%s", stack_buf);
    }
    else
    {
        std::string heap_buf(static_cast<size_t>(len) + 1, '\0');
        std::vsnprintf(heap_buf.data(), heap_buf.size(), format, args_copy);
        __android_log_print(prio, "hakuX-reshade", "%s", heap_buf.c_str());
    }
    va_end(args_copy);
}
} // namespace reshade::log

namespace reshade::resources
{
data_resource load_data_resource(unsigned short id)
{
    // The compiled DXBC copy shaders (IDR_FULLSCREEN_VS / IDR_COPY_PS) are
    // only used by the D3D copy pipeline, which never runs on Vulkan.
    (void)id;
    return { 0, nullptr };
}
} // namespace reshade::resources

namespace reshade::utils
{
bool execute_command(const std::string &command_line, const std::filesystem::path &working_directory, bool hide_window)
{
    (void)command_line;
    (void)working_directory;
    (void)hide_window;
    return false;
}

void play_sound_async(const std::filesystem::path &audio_file)
{
    (void)audio_file;
}
} // namespace reshade::utils

namespace reshade
{
// Windows-only input/update entry points, defined in upstream files that
// are not vendored (input_windows.cpp, input_windows_xinput.cpp,
// runtime_update_check.cpp). HakuX owns input (touch/gamepad) and updates,
// so these are stubs. All of them are null-safe in the runtime: _input and
// _input_gamepad are null-checked before every use (runtime.cpp).
bool input::is_keyboard_layout_german()
{
    // No PC keyboard layouts on Android.
    return false;
}

std::shared_ptr<input> input::register_window(window_handle window)
{
    // No Windows raw-input window on Android; HakuX feeds input itself.
    (void)window;
    return nullptr;
}

void input::next_frame()
{
}

std::shared_ptr<input_gamepad> input_gamepad::load()
{
    // No XInput on Android; HakuX handles gamepads itself.
    return nullptr;
}

void input_gamepad::next_frame()
{
}

void runtime::check_for_update()
{
    // No ReShade version check from inside the emulator; the app has its
    // own update flow.
}
} // namespace reshade

namespace reshadefx
{
// D3D-only codegens (effect_codegen_dxbc.cpp / effect_codegen_dxil.cpp are
// Windows-only and not vendored). Unreachable on Vulkan: runtime.cpp picks
// the codegen by renderer id and the Vulkan branch takes SPIR-V. They must
// still resolve: the NDK links shared libraries with --no-undefined.
codegen *create_codegen_dxbc(unsigned int shader_model, bool debug_info, bool uniforms_to_spec_constants, int optimization_level)
{
    (void)shader_model;
    (void)debug_info;
    (void)uniforms_to_spec_constants;
    (void)optimization_level;
    return nullptr;
}

codegen *create_codegen_dxil(unsigned int shader_model, bool debug_info, bool uniforms_to_spec_constants, int optimization_level)
{
    (void)shader_model;
    (void)debug_info;
    (void)uniforms_to_spec_constants;
    (void)optimization_level;
    return nullptr;
}
} // namespace reshadefx
