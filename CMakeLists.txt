cmake_minimum_required(VERSION 3.25)
project(Stone LANGUAGES NONE)

if(NOT APPLE)
    message(FATAL_ERROR "Stone requires macOS on Apple silicon.")
endif()

option(STONE_BUILD_APP_LIBRARY "Build the macOS APK library (requires Python and aapt2)" OFF)

add_subdirectory(src/macos/art-probe)
add_subdirectory(src/macos/apk-window)

if(STONE_BUILD_APP_LIBRARY)
    add_subdirectory(src/macos/app-library)
endif()
