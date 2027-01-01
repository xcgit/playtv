cmake_minimum_required(VERSION 3.22.1)
project(projemu C)

# 模拟器是 CPU 密集型，NDK Debug 默认 -O0 会让它跑得极慢。
# 强制 -O3 覆盖 Debug/Release 差异，保证任何构建类型下 core 都满速运行。
add_compile_options(-O3)

# ---- mGBA bare core (0.10.5) ----
get_filename_component(MGBA_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/mgba" ABSOLUTE)

set(BUILD_STATIC ON CACHE BOOL "" FORCE)
set(BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(DISABLE_FRONTENDS ON CACHE BOOL "" FORCE)
set(DISABLE_DEPS ON CACHE BOOL "" FORCE)
set(SKIP_LIBRARY OFF CACHE BOOL "" FORCE)
set(BUILD_GL OFF CACHE BOOL "" FORCE)
set(BUILD_GLES2 OFF CACHE BOOL "" FORCE)
set(BUILD_GLES3 OFF CACHE BOOL "" FORCE)
set(BUILD_PERF OFF CACHE BOOL "" FORCE)
set(BUILD_TEST OFF CACHE BOOL "" FORCE)
set(BUILD_SUITE OFF CACHE BOOL "" FORCE)
set(BUILD_LIBRETRO OFF CACHE BOOL "" FORCE)
set(BUILD_PYTHON OFF CACHE BOOL "" FORCE)
set(USE_DEBUGGERS OFF CACHE BOOL "" FORCE)
set(USE_GDB_STUB OFF CACHE BOOL "" FORCE)
set(USE_EDITLINE OFF CACHE BOOL "" FORCE)
set(USE_FFMPEG OFF CACHE BOOL "" FORCE)
set(USE_DISCORD_RPC OFF CACHE BOOL "" FORCE)
set(USE_LZMA OFF CACHE BOOL "" FORCE)
set(USE_LUA OFF CACHE BOOL "" FORCE)
set(USE_ELF OFF CACHE BOOL "" FORCE)
set(USE_SQLITE3 OFF CACHE BOOL "" FORCE)
set(USE_LIBZIP OFF CACHE BOOL "" FORCE)
set(USE_MINIZIP OFF CACHE BOOL "" FORCE)
set(USE_PNG OFF CACHE BOOL "" FORCE)
set(USE_ZLIB OFF CACHE BOOL "" FORCE)
set(M_CORE_GBA ON CACHE BOOL "" FORCE)
set(M_CORE_GB ON CACHE BOOL "" FORCE)
set(BUILD_LTO OFF CACHE BOOL "" FORCE)
set(SKIP_INSTALL_ALL ON CACHE BOOL "" FORCE)

add_subdirectory("${MGBA_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/mgba" EXCLUDE_FROM_ALL)

# add_compile_options 不会继承到 EXCLUDE_FROM_ALL 的 add_subdirectory 子项目，
# 必须显式给 mgba core target 加 -O3，否则 core 的 115 个编译单元仍是 -O0。
foreach(mgba_tgt mgba mgba-static)
    if(TARGET ${mgba_tgt})
        target_compile_options(${mgba_tgt} PRIVATE -O3)
    endif()
endforeach()

# ---- JNI bridge (GBA via mGBA + PSP/PS1/NDS via dlopen'd libretro cores) ----
add_library(projemu SHARED mgba_jni.c psp_libretro.c gba_gles.c)
target_compile_definitions(projemu PRIVATE USE_PTHREADS M_CORE_GBA M_CORE_GB)
target_include_directories(projemu PRIVATE
        "${MGBA_DIR}/include"
        "${MGBA_DIR}/src"
        "${CMAKE_CURRENT_BINARY_DIR}/mgba/include"
        "${CMAKE_CURRENT_SOURCE_DIR}")
target_link_libraries(projemu mgba android log dl EGL GLESv2)
