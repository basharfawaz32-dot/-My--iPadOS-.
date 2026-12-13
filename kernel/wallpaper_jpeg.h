// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

namespace idroid::wallpaper_jpeg {

void load_metadata(const char* cache_dir);
// Weak: tests link kernel/proc.cpp without the encoder, a guest object built only for the device.
bool applies(const char* path) __attribute__((weak));
void install(const char* path);

}  // namespace idroid::wallpaper_jpeg
