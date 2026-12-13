# SPDX-License-Identifier: GPL-3.0-or-later

cmake_minimum_required(VERSION 3.22)
project(idroid LANGUAGES C CXX ASM)

# Android arm64 only: configure with the NDK toolchain (scripts/build.sh).
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_compile_options(-Wall -Wextra -Wno-unused-parameter -fno-exceptions -fno-rtti
                    -fno-stack-protector -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0)

add_executable(ikernel
  kernel/main.cpp
  kernel/log.cpp
  kernel/darwin.cpp
  kernel/vm.cpp
  kernel/loader.cpp
  kernel/commpage.cpp
  kernel/path.cpp
  kernel/identity.cpp
  kernel/signals.cpp
  kernel/isa_compat.cpp
  kernel/entry.S
  kernel/trap.cpp
  kernel/bsd.cpp
  kernel/bsd_lock.cpp
  kernel/bsd_fd.cpp
  kernel/bsd_sysctl.cpp
  kernel/bsd_proc.cpp
  kernel/bsd_fs.cpp
  kernel/bsd_net.cpp
  kernel/bsd_if.cpp
  kernel/bsd_misc.cpp
  kernel/fileport.cpp
  kernel/codesign.cpp
  kernel/mach.cpp
  kernel/mig.cpp
  kernel/ipc.cpp
  kernel/iosurface.cpp
  kernel/gpu.cpp
  kernel/shm.cpp
  kernel/proc.cpp
  kernel/memobj.cpp
  kernel/iokit.cpp
  kernel/battery.cpp
  kernel/torch.cpp
  kernel/hostlink.cpp
  kernel/threads.cpp
  kernel/kevent.cpp
  kernel/wallpaper_jpeg.cpp
  ${CMAKE_CURRENT_BINARY_DIR}/wallpaper_jpeg.S
)
target_include_directories(ikernel PRIVATE kernel)
set_source_files_properties(kernel/wallpaper_jpeg.cpp
  PROPERTIES COMPILE_DEFINITIONS IDROID_EMBEDDED_WALLPAPER_JPEG)
target_link_options(ikernel PRIVATE -static)

# The wallpaper encoder runs under the guest's ABI. Link its freestanding code
# without a runtime or dynamic relocations before embedding it in ikernel.
set(wallpaper_src "${CMAKE_CURRENT_SOURCE_DIR}/guest/wallpaper/jpeg_layer.c")
set(wallpaper_elf "${CMAKE_CURRENT_BINARY_DIR}/wallpaper_jpeg.elf")
set(wallpaper_bin "${CMAKE_CURRENT_BINARY_DIR}/wallpaper_jpeg.bin")
set(wallpaper_cflags)
if(CMAKE_C_COMPILER_TARGET)
  list(APPEND wallpaper_cflags "--target=${CMAKE_C_COMPILER_TARGET}")
endif()
if(CMAKE_C_COMPILER_ID STREQUAL "GNU")
  list(APPEND wallpaper_cflags -fno-tree-vectorize -fno-tree-slp-vectorize)
else()
  list(APPEND wallpaper_cflags -fno-vectorize -fno-slp-vectorize)
endif()
add_custom_command(OUTPUT "${wallpaper_bin}"
  COMMAND "${CMAKE_C_COMPILER}" ${wallpaper_cflags}
    -O2 -ffreestanding -ffixed-x18 -fno-stack-protector -fno-jump-tables
    -nostdlib -static
    -Wl,-e,export_layer -Wl,--no-undefined "${wallpaper_src}" -o "${wallpaper_elf}"
  COMMAND "${CMAKE_OBJCOPY}" -O binary --only-section=.text "${wallpaper_elf}" "${wallpaper_bin}"
  DEPENDS "${wallpaper_src}" "${CMAKE_CURRENT_SOURCE_DIR}/guest/wallpaper/jpeg_abi.h"
  VERBATIM)
file(GENERATE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/wallpaper_jpeg.S" CONTENT
".section .rodata
.global wallpaper_jpeg_start, wallpaper_jpeg_end
wallpaper_jpeg_start:
.incbin \"${wallpaper_bin}\"
wallpaper_jpeg_end:
")
set_source_files_properties("${CMAKE_CURRENT_BINARY_DIR}/wallpaper_jpeg.S"
  PROPERTIES OBJECT_DEPENDS "${wallpaper_bin}")
