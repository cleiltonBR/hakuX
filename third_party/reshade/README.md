# ReShade FX runtime — vendored for HakuX

The real ReShade effect runtime + ReShadeFX compiler, vendored so the app
can run **all** `.fx` effects from the shader packs (not just the 4 native
GLSL equivalents of the v1 post-processing chain). Round 1: it builds; it
is not wired to anything yet (no runtime is created; the v1 native chain
stays the active post-processing path). Wiring (lifecycle, `on_present`,
JNI, dynamic UI) is round 2+.

## Pinned source

- Upstream: https://github.com/crosire/reshade, commit `e613e4d`
  ("Fix crash when installed as ddraw.dll").
- Submodules at the revisions pinned by that commit:
  `fpng 9257965`, `glad 598a636`, `jxl_simple_lossless 8dc970f`,
  `spirv 7845730`, `stb 6b5799b`, `stb_image_resize a4f303e`,
  `utfcpp 3218d78`, `vma 0f1a757`
  (`d3d12`, `imgui`, `minhook`, `openxr` were never initialized — not part
  of the subset).
- Why vendored instead of FetchContent/submodule: the workflow file cannot
  be touched (the GitHub App has no Workflows permission), so CI cannot
  clone ReShade; the build must be reproducible offline from the repo.

## Subset

Included: the ReShadeFX compiler (`source/effect_*`), the runtime core
(`runtime.cpp/.hpp`, `runtime_api.cpp`, `runtime_internal.hpp`,
`ini_file.*`, `state_block.*`, `input.*`), the Vulkan backend
implementation only (`source/vulkan/vulkan_impl_*`, no `vulkan.cpp`, no
`vulkan_hooks_*`), the public API headers (`include/reshade*.hpp`,
`reshade_events.hpp`), and the dependencies the subset needs (SPIRV-Headers
`spirv.hpp` + `GLSL.std.450.h`, VMA, utfcpp, stb + stb_image +
stb_image_resize + `stb_impl.c`, fpng, jxl_simple_lossless, glad generated
for Vulkan 1.3).

Explicitly OUT: the Windows injector/hooks (`dll_main.cpp`, `hook*.cpp`,
`vulkan_hooks_*`, `vulkan.cpp`), all D3D/OpenGL/OpenVR/OpenXR backends,
the ImGui overlay (`runtime_gui*.cpp`, `imgui_*`, `RESHADE_GUI=OFF`),
add-ons (`RESHADE_ADDON=0`, `.addonfx`), the generic depth addon
(Windows-only), `runtime_manager.cpp` (only referenced by the hook files),
`dll_log.cpp` / `dll_resources.cpp` / `platform_utils_windows.cpp`
(Windows-only; the HakuX-owned `native/reshade_bridge.cpp` implements the
symbols the subset needs from them), `effect_codegen_dxbc.cpp` /
`effect_codegen_dxil.cpp` (Windows-only: `<d3dcompiler.h>`, `<dxcapi.h>` —
upstream includes them only on Windows, see its `CMakeLists.txt:422-423`).

## Patches (HakuX)

1. **Lexer, 1 line** (`source/effect_lexer.cpp`): `#if 0` → `#if 1` on the
   manual float-parse fallback. The NDK r27 libc++ (LLVM 18) has no
   `std::from_chars` overload for float (added in LLVM 20); the fallback
   code is upstream's own, only disabled. (CI uses NDK 29, which already
   has it — the patch makes the build NDK-version independent.)
2. **fpng x86 flags — MOOT.** Upstream `deps/CMakeLists.txt` adds
   `-mpclmul -msse2 -msse4` to fpng on non-MSVC builds (fatal on ARM64).
   The HakuX `native/cmake/reshade.cmake` is hand-written and never adds
   those flags; no patch needed.
3. **ImGui in configure — MOOT.** Upstream `deps/CMakeLists.txt` defines
   the ImGui target unconditionally, failing the configure without the
   imgui submodule. The hand-written CMake never mentions ImGui
   (`RESHADE_GUI` is left undefined, i.e. off).
4. **`res/version.h` — GENERATED.** The file does not exist upstream (it
   is emitted by `tools/update_version.ps1`); `runtime.cpp` includes it.
   Generated here in the script's exact format, pinned to 6.5.0
   (`VERSION_FULL 6.5.0.0`, product string `6.5.0 UNOFFICIAL` — no
   `sign.pfx`, as the script would emit).
5. **Windows-isms in `runtime.cpp` / `ini_file.cpp`** (`Patch 5`):
   - The `<emmintrin.h>` / `<smmintrin.h>` / `<immintrin.h>` includes are
     guarded to x86 (the HDR screenshot path is the only user).
   - `_wfsopen` (5 sites in `runtime.cpp`, 2 in `ini_file.cpp`) gains a
     `#ifndef _WIN32` branch with `fopen` (same idiom
     `effect_preprocessor.cpp` already uses upstream).
   - The HDR screenshot conversion (`case 4`, f16 → BT.2020 → PQ) keeps
     the upstream SSE path on x86 and gets a scalar fallback elsewhere
     (same math: half→float, the BT.709→BT.2020 matrix from the code,
     linear→PQ with the `PQ_m1/m2/c1/c2/c3` constants, ×65536, saturate
     to u16). The SSE path is dead on ARM at runtime anyway
     (`fpng_cpu_supports_sse41()` is false off x86) but must compile.
6. **Vulkan-only state block** (`source/state_block.cpp`): upstream
   dispatches here to the D3D9/D3D10/D3D11/OpenGL state-block
   implementations, which need `<d3d9.h>` / `<glad/gl.h>` /
   `<glad/wgl.h>` — none exist on Android. The HakuX runtime only ever
   creates a Vulkan device, for which upstream falls through to the
   default case everywhere (null handle; apply/capture no-ops); this
   file keeps exactly that behavior.
7. **`HWND` → `void *`** (`source/vulkan/vulkan_impl_swapchain.*`):
   `HWND` is a Windows type with no declaration anywhere in the tree
   (nothing defines it outside the Windows SDK); the handle is stored
   opaquely and `get_hwnd()` already returns `void *`. HakuX passes
   `nullptr` on Android (no window handle).
8. **MSVC secure CRT in `runtime.cpp`** (`Patch 8`, found by the local
   ARM64 build): `getenv_s` → `std::getenv` on non-Windows (macro
   expansion reads env vars); `localtime_s(&tm, &t)` → `localtime_r(&t,
   &tm)` (2 sites: Date macros, special `date` uniform);
   `std::to_string(duration.count())` → cast to `long long` first (2
   sites: file mtimes for the effect-change hash — the NDK libc++
   `file_time_type::duration::rep` converts ambiguously to every integer
   `to_string` overload).
9. **Vulkan 1.4 core names → 1.3 KHR names** (`Patch 9`):
   `vk.CmdPushDescriptorSet` → `vk.CmdPushDescriptorSetKHR` (3 sites in
   `vulkan_impl_command_list.cpp`). Upstream at this commit targets
   Vulkan 1.4, where `VK_KHR_push_descriptor` was promoted to core, but
   the HakuX device and the NDK headers are Vulkan 1.3 and the runtime
   itself gates push descriptors on the KHR extension
   (`vk.KHR_push_descriptor`, `device_caps::partial_push_descriptor_updates`).
   The KHR entry point is ABI-identical and resolves on 1.3 devices;
   the core 1.4 name would be a null function pointer there.
   The other 1.4-only name the subset uses,
   `VkVertexInputBindingDivisorDescription` /
   `VkPipelineVertexInputDivisorStateCreateInfo`, needs NO patch: the
   regenerated glad (below) declares both (core name + KHR typedef).

## Glad (vendored loader)

Generated with the crosire/glad glad2 generator in `deps/glad`
(`glad 2.0.8`, `--mx`, no `--alias`), for **Vulkan 1.3**, from the
upstream extension list (54) plus `VK_KHR_vertex_attribute_divisor`
(55 total — the divisor extension was missing, which is why the
`VkVertexInputBindingDivisorDescription` type was undeclared). The exact
command is recorded in the header comment of `deps/glad/include/glad/vulkan.h`
(`--api='vulkan=1.3' --extensions='...' c --mx`); reproduce it with the
live Khronos `vk.xml` (the pinned `deps/glad` registry is 1.3-era and
lacks `VK_KHR_maintenance9/10` and `VK_KHR_swapchain_maintenance1`).
`vk_platform.h` is fetched from the same Vulkan-Headers repo (the
generator downloads it in `post_generate`; urllib fails through the
proxy here, so it was fetched with curl). Regeneration notes and the
venv live in `~/workspace/reshade-vendor/` (`glad-work/vk.xml`,
`glad-extensions-orig.txt`, `venv/`).

`glad/vulkan.h` must be included before the NDK `<vulkan/vulkan.h>`
(via VMA's `vk_mem_alloc.h`) in any translation unit that uses both —
`vulkan_impl_device.hpp` already orders them that way.

## Known link notes

- `create_codegen_dxbc` / `create_codegen_dxil` are **stubbed in the
  HakuX bridge** (`native/reshade_bridge.cpp`, returning `nullptr`).
  Their files are Windows-only, as upstream, and they are unreachable on
  Android: the runtime picks the codegen by renderer id and Vulkan uses
  SPIR-V. The stubs must exist because the NDK links shared libraries
  with `--no-undefined` — an undefined reference fails the link even
  though nothing ever calls it.
- The Windows-only input/update entry points (`input::register_window`,
  `input::next_frame`, `input::is_keyboard_layout_german`,
  `input_gamepad::load`, `input_gamepad::next_frame`,
  `runtime::check_for_update`, from `input_windows.cpp`,
  `input_windows_xinput.cpp`, `runtime_update_check.cpp`) are likewise
  stubbed in the bridge: HakuX owns input (touch/gamepad) and updates.
  The stubs return `nullptr`/`false`/no-op, and the runtime null-checks
  `_input` / `_input_gamepad` before every use.
- `need_copy_pipeline` is false on Vulkan, so the
  `load_data_resource(IDR_FULLSCREEN_VS / IDR_COPY_PS)` call in
  `runtime.cpp` is dead code — but the symbol must still resolve, so the
  bridge stubs it (`{ 0, nullptr }`). The `.cso` blobs are not vendored.
- The vendored glad was generated for **Vulkan 1.3** (see above),
  matching the HakuX Vulkan version. The device stays 1.3; the 1.4 core
  names in the ReShade code are handled by Patch 9.

## Licenses

- ReShade runtime + ReShadeFX: **BSD-3-Clause**, Copyright 2014 Patrick
  Mours (`LICENSE.md`).
- SPIRV-Headers: MIT-style (Khronos) — `deps/spirv/LICENSE`.
- VMA: MIT — `deps/vma/LICENSE.txt`.
- utfcpp: Boost 1.0 — `deps/utfcpp/LICENSE`.
- stb / stb_image_resize: public domain / MIT — `deps/stb/LICENSE`,
  `deps/stb_image_resize/LICENSE`.
- glad: MIT — `deps/glad/LICENSE`.
- fpng: Unlicense (see the header of `deps/fpng/src/fpng.h`).
- jxl_simple_lossless: BSD-style — `deps/jxl_simple_lossless/LICENSE`.

## Reproducing this tree

`~/workspace/reshade-vendor/stage-vendor.sh` copies the subset from the
pinned clone (`~/workspace/reshade-vendor/reshade`, commit `e613e4d`,
submodules at the revisions above; glad generated once into
`~/workspace/reshade-vendor/glad-target/`) and
`~/workspace/reshade-vendor/apply-patches.py` applies patches 1, 5, 6, 7,
8, 9 and generates `res/version.h`, asserting each replacement's exact
upstream context. The README is copied in by `stage-vendor.sh` from
`~/workspace/reshade-vendor/reshade-README.md`.
