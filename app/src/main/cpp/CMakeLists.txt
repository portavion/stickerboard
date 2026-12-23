cmake_minimum_required(VERSION 3.22.1)
project(stickerboard_webp LANGUAGES C CXX)

include(FetchContent)

add_compile_options(-O3)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_ANIM_UTILS OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_CWEBP OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_DWEBP OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_GIF2WEBP OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_IMG2WEBP OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_VWEBP OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_WEBPINFO OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_LIBWEBPMUX ON CACHE BOOL "" FORCE)
set(WEBP_BUILD_WEBPMUX OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_EXTRAS OFF CACHE BOOL "" FORCE)
set(WEBP_BUILD_FUZZTEST OFF CACHE BOOL "" FORCE)

FetchContent_Declare(
    libwebp
    URL https://storage.googleapis.com/downloads.webmproject.org/releases/webp/libwebp-1.6.0.tar.gz
    URL_HASH SHA256=e4ab7009bf0629fd11982d4c2aa83964cf244cffba7347ecd39019a9e38c4564
)
FetchContent_MakeAvailable(libwebp)

add_library(stickerboard_webp SHARED webp_anim_jni.cpp)
target_compile_features(stickerboard_webp PRIVATE cxx_std_17)
target_include_directories(stickerboard_webp PRIVATE ${libwebp_SOURCE_DIR}/src)
target_link_libraries(stickerboard_webp PRIVATE libwebpmux webp log)
target_link_options(stickerboard_webp PRIVATE "-Wl,-z,max-page-size=16384")
