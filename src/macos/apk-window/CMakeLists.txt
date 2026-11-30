cmake_minimum_required(VERSION 3.25)
project(StoneMacApkWindow LANGUAGES Swift)

if(NOT APPLE)
    message(FATAL_ERROR "StoneMacApkWindow requires macOS.")
endif()

get_filename_component(stone_root "${CMAKE_CURRENT_SOURCE_DIR}/../../.." ABSOLUTE)
add_executable(StoneMacApkWindow MACOSX_BUNDLE Window.swift)
target_compile_options(StoneMacApkWindow PRIVATE -module-cache-path "${CMAKE_CURRENT_BINARY_DIR}/ModuleCache")
target_link_libraries(StoneMacApkWindow PRIVATE "-framework AppKit")
set_target_properties(StoneMacApkWindow PROPERTIES
    MACOSX_BUNDLE_GUI_IDENTIFIER "com.trebledot.stone.apkwindow"
    MACOSX_BUNDLE_BUNDLE_NAME "Stone APK Window"
    RUNTIME_OUTPUT_DIRECTORY "${stone_root}/bin/macos-arm64/$<CONFIG>")
