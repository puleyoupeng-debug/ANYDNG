cmake_minimum_required(VERSION 3.22.1)
project(anycam_raw C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ---------------------------------------------------------------------------
# LebRAW 0.21.2 — primary decoder.
# Handles standard DNG, tiled/16-bit DNG, DNG OpcodeLists (lens + gain maps)
# and several vendor RAW variants. Falls back to dcraw if it cannot open a file.
# ---------------------------------------------------------------------------
file(GLOB_RECURSE LIBRAW_SOURCES
    "${CMAKE_CURRENT_SOURCE_DIR}/libraw/src/*.cpp")
# src/write/ is required: mem_image.cpp references LibRaw::tiff_head() defined there.
# *_ph.cpp are "placeholder" stubs (dcraw_process → LIBRAW_NOT_IMPLEMENTED).
list(FILTER LIBRAW_SOURCES EXCLUDE REGEX "_ph\\.cpp$")

add_library(libraw STATIC ${LIBRAW_SOURCES})
target_include_directories(libraw PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/libraw)
target_compile_definitions(libraw PRIVATE
    LIBRAW_NODLL
    USE_ZLIB
    _FILE_OFFSET_BITS=64
)
target_compile_options(libraw PRIVATE -w -fPIC -O2)
set_target_properties(libraw PROPERTIES POSITION_INDEPENDENT_CODE ON)

# ---------------------------------------------------------------------------
# dcraw — fallback decoder (kept because it reads a few formats LibRaw rejects)
# ---------------------------------------------------------------------------
add_library(dcraw STATIC dcraw_bridge.c)
target_compile_definitions(dcraw PRIVATE
    NO_JASPER
    NO_LCMS
    NO_JPEG
    _FILE_OFFSET_BITS=64
)
target_compile_options(dcraw PRIVATE -w -fPIC)
set_target_properties(dcraw PROPERTIES POSITION_INDEPENDENT_CODE ON)

# ---------------------------------------------------------------------------
# JNI bridge
# ---------------------------------------------------------------------------
add_library(anycam_raw SHARED raw_jni.cpp)
target_include_directories(anycam_raw PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(anycam_raw PRIVATE
    libraw
    dcraw
    jnigraphics
    android
    log
    m
    z
)
