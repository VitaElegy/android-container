cmake_minimum_required(VERSION 3.22.1)
project(guest_native C)

add_library(guestnative SHARED guest_native.c)
target_compile_options(guestnative PRIVATE -O2 -fvisibility=hidden)
target_link_options(guestnative PRIVATE -Wl,-z,max-page-size=16384)

target_link_libraries(guestnative log dl)

add_library(guest_l2_aux SHARED l2_aux.c)
target_compile_options(guest_l2_aux PRIVATE -O2 -fvisibility=hidden)
target_link_options(guest_l2_aux PRIVATE -Wl,-z,max-page-size=16384)
