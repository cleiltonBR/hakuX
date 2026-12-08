# ReShade FX runtime (vendored, third_party/reshade): the real FX compiler
# + Vulkan effect runtime. Pinned to upstream commit e613e4d; see
# third_party/reshade/README.md for the subset, the patches and the licenses.
#
# Round 1: the target builds; it is not wired to anything yet (no runtime
# is created, nothing links it). Round 2 wires it in: native/reshade_hakux.cpp
# (the manager) links this target into hakuxcore and drives the runtime
# from the present. The v1 native post-processing chain stays the fallback
# while the runtime has no technique enabled.
set(NC_RESHADE "${NC_REPO}/third_party/reshade")

add_library(nc_reshade STATIC
  ${NC_RESHADE}/source/effect_lexer.cpp
  ${NC_RESHADE}/source/effect_parser_exp.cpp
  ${NC_RESHADE}/source/effect_parser_stmt.cpp
  ${NC_RESHADE}/source/effect_preprocessor.cpp
  ${NC_RESHADE}/source/effect_expression.cpp
  ${NC_RESHADE}/source/effect_symbol_table.cpp
  ${NC_RESHADE}/source/effect_codegen_spirv.cpp
  ${NC_RESHADE}/source/effect_codegen_glsl.cpp
  ${NC_RESHADE}/source/effect_codegen_hlsl.cpp
  ${NC_RESHADE}/source/runtime.cpp
  ${NC_RESHADE}/source/runtime_api.cpp
  ${NC_RESHADE}/source/ini_file.cpp
  ${NC_RESHADE}/source/state_block.cpp
  ${NC_RESHADE}/source/input.cpp
  ${NC_RESHADE}/source/vulkan/vulkan_impl_device.cpp
  ${NC_RESHADE}/source/vulkan/vulkan_impl_command_list.cpp
  ${NC_RESHADE}/source/vulkan/vulkan_impl_command_list_immediate.cpp
  ${NC_RESHADE}/source/vulkan/vulkan_impl_command_queue.cpp
  ${NC_RESHADE}/source/vulkan/vulkan_impl_swapchain.cpp
  ${NC_RESHADE}/source/vulkan/vulkan_impl_type_convert.cpp
  ${NC_RESHADE}/deps/fpng/src/fpng.cpp
  ${NC_RESHADE}/deps/jxl_simple_lossless/simple_lossless.cc
  ${NC_RESHADE}/deps/stb_impl.c
  ${NC_RESHADE}/deps/glad/src/vulkan.c
  ${CMAKE_CURRENT_LIST_DIR}/../reshade_bridge.cpp
)
# The HakuX-owned bridge (logcat log, path globals, resource/command stubs
# for the Windows-only parts that are not vendored).
# PUBLIC: the HakuX manager (native/reshade_hakux.cpp, round 2) includes
# the runtime's headers through this target, so hakuxcore inherits them.
target_include_directories(nc_reshade PUBLIC
  ${NC_RESHADE}/source
  ${NC_RESHADE}/include
  ${NC_RESHADE}/res
  ${NC_RESHADE}/deps/spirv/include/spirv/unified1
  ${NC_RESHADE}/deps/vma/include
  ${NC_RESHADE}/deps/utfcpp/source
  ${NC_RESHADE}/deps/stb
  ${NC_RESHADE}/deps/stb_image
  ${NC_RESHADE}/deps/stb_image_resize
  ${NC_RESHADE}/deps/fpng/src
  ${NC_RESHADE}/deps/jxl_simple_lossless
  ${NC_RESHADE}/deps/glad/include
)
# Upstream builds the runtime as C++17; the HakuX project defaults to C++20
# (std::filesystem::u8path, used by the runtime, was removed in C++20).
set_target_properties(nc_reshade PROPERTIES CXX_STANDARD 17 CXX_STANDARD_REQUIRED ON)
target_compile_definitions(nc_reshade PRIVATE
  RESHADE_ADDON=0
  # RESHADE_GUI intentionally undefined (off): no ImGui overlay, the HakuX
  # Kotlin UI commands everything through the public API (round 2+).
  # RESHADE_LOCALIZATION intentionally undefined (MSVC-only upstream).
)
# VMA_IMPLEMENTATION belongs in exactly one TU (upstream does the same),
# and upstream disables both the static and the dynamic Vulkan function
# tables (deps/CMakeLists.txt:314-315): the runtime fills a
# VmaVulkanFunctions struct from the glad dispatch table instead
# (vulkan_impl_device.cpp:28). Without these two defines VMA defaults to
# static functions and calls the bare vk* globals, which glad does not
# declare (glad only provides them as context members).
set_source_files_properties(${NC_RESHADE}/source/vulkan/vulkan_impl_device.cpp
  PROPERTIES COMPILE_DEFINITIONS "VMA_IMPLEMENTATION;VMA_STATIC_VULKAN_FUNCTIONS=0;VMA_DYNAMIC_VULKAN_FUNCTIONS=0")
# Upstream enables the SSE4.1/F16C intrinsics of the HDR screenshot path
# on x86 only; mirror that so the vendored code stays x86-compilable too.
# (On Android this never fires: the build is arm64-v8a.)
if(NOT MSVC AND CMAKE_SYSTEM_PROCESSOR MATCHES "^(x86_64|AMD64|amd64|i[3-6]86|x86)$")
  set_source_files_properties(${NC_RESHADE}/source/runtime.cpp
    PROPERTIES COMPILE_OPTIONS "-msse4.1;-mf16c")
endif()
target_link_libraries(nc_reshade PRIVATE log)
