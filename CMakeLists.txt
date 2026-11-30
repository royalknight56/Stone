cmake_minimum_required(VERSION 3.25)
project(Stone LANGUAGES NONE)

if(NOT APPLE)
    message(FATAL_ERROR "Stone requires macOS on Apple silicon.")
endif()

add_subdirectory(src/macos/app-library)
add_subdirectory(src/macos/art-probe EXCLUDE_FROM_ALL)
