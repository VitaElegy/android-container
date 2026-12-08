cmake_minimum_required(VERSION 3.22.1)
project(container_native C ASM)

add_library(container_native SHARED native_main.c io_hook.c proc_view.c seccomp_probe.c seccomp_path.c art_shim.c art_shim.S art_probe.c sensor_hub.c audio_hub.c camera_hub.c)
target_compile_options(container_native PRIVATE -fvisibility=hidden -O2)
target_link_options(container_native PRIVATE -Wl,-z,max-page-size=16384)
target_link_libraries(container_native log dl m)

# 用于验证 PLT/GOT hook 的“客体 native 库”样本
add_library(hooktest SHARED hooktest.c)
target_compile_options(hooktest PRIVATE -O2)
