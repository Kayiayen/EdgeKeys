cmake_minimum_required(VERSION 3.22.1)
project(edgekeys_native C)

# The root helper is a standalone PIE *executable*, not a JNI library. AGP
# packages CMake targets whose output name ends in ".so", so the executable is
# named "libedgekeys_helper.so" (PREFIX lib + SUFFIX .so). The installer then
# extracts it to nativeLibraryDir with the executable bit intact (enabled by
# packaging.jniLibs.useLegacyPackaging = true in app/build.gradle), and
# RootManager runs it via Magisk su.
add_executable(edgekeys_helper uinput_keyboard.c)

set_target_properties(edgekeys_helper PROPERTIES
        PREFIX "lib"
        SUFFIX ".so")

target_compile_features(edgekeys_helper PRIVATE c_std_99)
target_compile_options(edgekeys_helper PRIVATE -Wall -Wextra -O2)
