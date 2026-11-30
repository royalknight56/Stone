cmake_minimum_required(VERSION 3.25)
project(StoneMacArtProbe LANGUAGES C CXX)

if(NOT APPLE)
    message(FATAL_ERROR "StoneMacArtProbe requires macOS on Apple silicon.")
endif()

get_filename_component(stone_root "${CMAKE_CURRENT_SOURCE_DIR}/../../.." ABSOLUTE)
set(image_dir "${stone_root}/src/windows/image-tools")
set(miniz_dir "${stone_root}/oss/miniz")

configure_file("${image_dir}/MinizExport.h.in" miniz_export.h COPYONLY)
add_library(stone-mac-probe-zip STATIC
    "${miniz_dir}/miniz.c" "${miniz_dir}/miniz_tinfl.c" "${miniz_dir}/miniz_zip.c")
target_include_directories(stone-mac-probe-zip PUBLIC "${miniz_dir}" "${CMAKE_CURRENT_BINARY_DIR}")
target_compile_definitions(stone-mac-probe-zip PUBLIC
    MINIZ_NO_ZLIB_APIS MINIZ_NO_DEFLATE_APIS MINIZ_NO_STDIO)

add_executable(StoneMacArtProbe main.cpp AndroidImage.cpp ArtHeapWindow.cpp
    "${image_dir}/Image.cpp" "${image_dir}/Ext4.cpp" "${image_dir}/Erofs.cpp")
target_include_directories(StoneMacArtProbe PRIVATE "${image_dir}" "${stone_root}/src/windows/subsystem/loader")
target_compile_features(StoneMacArtProbe PRIVATE cxx_std_20)
target_link_libraries(StoneMacArtProbe PRIVATE stone-mac-probe-zip)
set_target_properties(StoneMacArtProbe PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${stone_root}/bin/macos-arm64/$<CONFIG>")
