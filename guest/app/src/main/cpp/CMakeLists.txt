cmake_minimum_required(VERSION 3.22.1)
project(guest_native C)

add_library(guestnative SHARED guest_native.c)
target_compile_options(guestnative PRIVATE -O2 -fvisibility=hidden)

target_link_libraries(guestnative log)
