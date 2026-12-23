# Builds the EdgeKeys root helper as a plain ELF *executable*, but names it
# "libedgekeys_helper.so" (lib prefix + .so suffix) so the Android Gradle
# Plugin packages it like a native library:
#   1. AGP packs the target output into the APK under lib/<abi>/;
#   2. with useLegacyPackaging=true it is extracted to nativeLibraryDir,
#      where RootManager can hand it to Magisk su for exec().
# As a second, independent safety net this CMake run also stages the binary
# into app/build/ek_helper/<abi>/, which app/build.gradle registers as an
# additional jniLibs source directory (see pickFirsts there).
cmake_minimum_required(VERSION 3.22.1)
project(edgekeys_helper LANGUAGES C)

add_executable(edgekeys_helper
        uinput_keyboard.c)

set_target_properties(edgekeys_helper PROPERTIES
        PREFIX "lib"
        SUFFIX ".so"
        C_STANDARD 99
        C_STANDARD_REQUIRED ON)

target_compile_options(edgekeys_helper PRIVATE
        -Wall -Wextra -Os)

# Stage the executable where the app module's jniLibs source set can find it.
# ANDROID_ABI is provided by the NDK toolchain for each per-ABI CMake run.
set_target_properties(edgekeys_helper PROPERTIES
        RUNTIME_OUTPUT_DIRECTORY
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/ek_helper/${ANDROID_ABI}")
