/*
 * Copyright (C) 2023 Patrick Mours
 * SPDX-License-Identifier: BSD-3-Clause
 */

// HakuX (patch 6): Vulkan-only state block. Upstream dispatches here to the
// D3D9/D3D10/D3D11/OpenGL state-block implementations, but those need
// <d3d9.h> / <glad/gl.h> / <glad/wgl.h>, which do not exist on Android, and
// the HakuX runtime only ever creates a Vulkan device. For Vulkan the
// upstream code falls through to the default case everywhere below (create
// returns a null handle; apply/capture are no-ops), so this file keeps
// exactly that behavior.

#include "state_block.hpp"

void reshade::api::create_state_block(api::device *device, state_block *out_state_block)
{
	(void)device;
	*out_state_block = { 0 };
}
void reshade::api::destroy_state_block(api::device *device, state_block state_block)
{
	(void)device;
	(void)state_block;
}

void reshade::api::apply_state(api::command_list *cmd_list, state_block state_block)
{
	(void)cmd_list;
	(void)state_block;
}
void reshade::api::capture_state(api::command_list *cmd_list, state_block state_block)
{
	(void)cmd_list;
	(void)state_block;
}
