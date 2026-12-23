cmake_minimum_required(VERSION 3.22.1)
project(edgekeys_native C)

# ---------------------------------------------------------------------------
# edgekeys_helper: the root helper *executable* (see uinput_keyboard.c).
#
# AGP only reliably builds and packages *shared-library* targets from CMake,
# so:
#   1. edgekeys_bootstrap (SHARED, no-op) is a target AGP always builds;
#      add_dependencies() forces edgekeys_helper to compile along with it.
#   2. A POST_BUILD step copies the helper binary into
#      app/src/main/jniLibs/<abi>/libedgekeys_helper.so - files under jniLibs
#      are guaranteed to be packaged into the APK (and, with
#      packagingOptions.jniLibs.useLegacyPackaging = true, extracted to
#      nativeLibraryDir with the executable bit intact).
#   3. At runtime RootManager copies it out of nativeLibraryDir (or the APK
#      itself), chmods it executable and starts it via Magisk su.
# ---------------------------------------------------------------------------
add_executable(edgekeys_helper uinput_keyboard.c)

target_compile_options(edgekeys_helper PRIVATE
        -std=gnu99
        -Wall
        -Wextra
        -O2)

add_library(edgekeys_bootstrap SHARED bootstrap.c)
add_dependencies(edgekeys_bootstrap edgekeys_helper)

add_custom_command(TARGET edgekeys_bootstrap POST_BUILD
        COMMAND ${CMAKE_COMMAND} -E make_directory
                "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}"
        COMMAND ${CMAKE_COMMAND} -E copy
                "$<TARGET_FILE:edgekeys_helper>"
                "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libedgekeys_helper.so"
        COMMENT "Staging libedgekeys_helper.so into jniLibs/${ANDROID_ABI}")
