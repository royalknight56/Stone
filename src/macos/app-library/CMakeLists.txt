cmake_minimum_required(VERSION 3.25)
if(POLICY CMP0157)
    cmake_policy(SET CMP0157 NEW)
endif()
project(StoneApp LANGUAGES Swift)

if(NOT APPLE)
    message(FATAL_ERROR "Stone requires macOS.")
endif()

get_filename_component(stone_root "${CMAKE_CURRENT_SOURCE_DIR}/../../.." ABSOLUTE)
set(STONE_APP_LIBRARY_RUNTIME_DIR "${stone_root}/build/macos-arm64" CACHE PATH "Stone macOS runtime build")
set(STONE_APP_LIBRARY_BIN_DIR "${stone_root}/bin/macos-arm64/Debug" CACHE PATH "Stone macOS runtime artifacts")
set(STONE_APP_LIBRARY_IMAGE "${STONE_APP_LIBRARY_RUNTIME_DIR}/android16-art" CACHE PATH "Extracted Android image")
set(STONE_APP_LIBRARY_ART "${STONE_APP_LIBRARY_RUNTIME_DIR}/art-runtime" CACHE PATH "Rebuilt ART runtime")
set(STONE_APP_LIBRARY_ANGLE_DIR "" CACHE PATH "Optional macOS ANGLE directory")
set(STONE_APP_LIBRARY_WEBVIEW_PROVIDER "" CACHE STRING "Optional WebView APK path relative to the image")
set(STONE_APP_LIBRARY_IMAGE_PACKAGES "" CACHE STRING "Additional WebView package paths relative to the image")
find_program(STONE_APP_LIBRARY_PYTHON NAMES python3 REQUIRED)
find_program(STONE_APP_LIBRARY_AAPT2 NAMES aapt2 REQUIRED)

if(STONE_APP_LIBRARY_WEBVIEW_PROVIDER AND NOT STONE_APP_LIBRARY_ANGLE_DIR)
    message(FATAL_ERROR "Set STONE_APP_LIBRARY_ANGLE_DIR to enable WebView.")
endif()

function(json_string output value)
    string(REPLACE "\\" "\\\\" value "${value}")
    string(REPLACE "\"" "\\\"" value "${value}")
    string(REPLACE "\t" "\\t" value "${value}")
    string(REPLACE "\n" "\\n" value "${value}")
    string(REPLACE "\r" "\\r" value "${value}")
    set(${output} "\"${value}\"" PARENT_SCOPE)
endfunction()

set(python "${STONE_APP_LIBRARY_PYTHON}")
set(runner "${stone_root}/tools/macos/run_apk.py")
set(aapt2 "${STONE_APP_LIBRARY_AAPT2}")
set(loader "${STONE_APP_LIBRARY_RUNTIME_DIR}/loader/release/linux-run")
set(image "${STONE_APP_LIBRARY_IMAGE}")
set(art "${STONE_APP_LIBRARY_ART}")
set(guest "${STONE_APP_LIBRARY_BIN_DIR}/test/apk-window/stone-apk-guest")
set(bootstrapDex "${STONE_APP_LIBRARY_BIN_DIR}/test/apk-window/bootstrap.dex")
set(runtime_keys python runner aapt2 loader image art guest bootstrapDex)
if(STONE_APP_LIBRARY_ANGLE_DIR)
    set(angleDir "${STONE_APP_LIBRARY_ANGLE_DIR}")
    set(guestGles "${STONE_APP_LIBRARY_BIN_DIR}/graphics/libGLES_aim.so")
    set(guestGrallocMapper "${STONE_APP_LIBRARY_BIN_DIR}/graphics/mapper.aim.so")
    list(APPEND runtime_keys angleDir guestGles guestGrallocMapper)
endif()
if(STONE_APP_LIBRARY_WEBVIEW_PROVIDER)
    set(webviewProvider "${STONE_APP_LIBRARY_WEBVIEW_PROVIDER}")
    list(APPEND runtime_keys webviewProvider)
endif()

set(runtime "{}")
foreach(key IN LISTS runtime_keys)
    json_string(value "${${key}}")
    string(JSON runtime SET "${runtime}" "${key}" "${value}")
endforeach()
set(image_packages "[]")
set(index 0)
foreach(package IN LISTS STONE_APP_LIBRARY_IMAGE_PACKAGES)
    json_string(value "${package}")
    string(JSON image_packages SET "${image_packages}" ${index} "${value}")
    math(EXPR index "${index} + 1")
endforeach()
string(JSON runtime SET "${runtime}" imagePackages "${image_packages}")
set(runtime_config "${CMAKE_CURRENT_BINARY_DIR}/StoneRuntime.json")
file(GENERATE OUTPUT "${runtime_config}" CONTENT "${runtime}\n")

set(output_dir "${stone_root}/bin/macos-arm64/$<CONFIG>")
set(bundle_dir "${output_dir}/Stone.app")
set(bundle_resources "${bundle_dir}/Contents/Resources")
set(market_catalog "${stone_root}/tools/macos/market_catalog.py")
set(featured_apps "${CMAKE_CURRENT_SOURCE_DIR}/FeaturedMarketApps.json")

add_subdirectory(../apk-window "${CMAKE_CURRENT_BINARY_DIR}/apk-window")
set_target_properties(StoneMacApkWindow PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${bundle_dir}/Contents/Helpers")

add_executable(Stone MACOSX_BUNDLE
    AppLibrary.swift AppLibraryStore.swift AppLibraryRuntime.swift AppMarket.swift AppMarketView.swift)
add_dependencies(Stone StoneMacApkWindow)
target_compile_options(Stone PRIVATE -module-cache-path "${CMAKE_CURRENT_BINARY_DIR}/ModuleCache")
target_link_libraries(Stone PRIVATE "-framework AppKit" "-framework UniformTypeIdentifiers")
set_target_properties(Stone PROPERTIES
    MACOSX_BUNDLE_GUI_IDENTIFIER "com.trebledot.stone.applibrary"
    MACOSX_BUNDLE_BUNDLE_NAME "Stone"
    LINK_DEPENDS "${runtime_config};${market_catalog};${featured_apps}"
    Swift_COMPILATION_MODE singlefile
    RUNTIME_OUTPUT_DIRECTORY "${output_dir}")
add_custom_command(TARGET Stone POST_BUILD
    BYPRODUCTS "${bundle_resources}/StoneRuntime.json" "${bundle_resources}/market_catalog.py"
               "${bundle_resources}/FeaturedMarketApps.json"
    COMMAND "${CMAKE_COMMAND}" -E make_directory "${bundle_resources}"
    COMMAND "${CMAKE_COMMAND}" -E copy_if_different "${runtime_config}" "${market_catalog}" "${featured_apps}"
            "${bundle_resources}"
    VERBATIM)
