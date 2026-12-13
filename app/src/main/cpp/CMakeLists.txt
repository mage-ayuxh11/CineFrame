cmake_minimum_required(VERSION 3.22.1)
project("cineframe_native" LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(
    cineframe_native
    SHARED
    burst_merge_core.cpp
    burst_merge_jni.cpp
)

find_library(jnigraphics-lib jnigraphics)
target_link_libraries(
    cineframe_native
    PRIVATE
    ${jnigraphics-lib}
)
