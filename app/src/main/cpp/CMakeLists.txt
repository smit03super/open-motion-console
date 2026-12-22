cmake_minimum_required(VERSION 3.22.1)
project(openmotion C)

add_library(openmotion SHARED cpu_delegate.c)
target_compile_options(openmotion PRIVATE -Wall -Wextra -Werror -Os -fvisibility=hidden)
target_link_libraries(openmotion dl)
