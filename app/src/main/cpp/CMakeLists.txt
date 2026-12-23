cmake_minimum_required(VERSION 3.22.1)
project(edgekeys_native C)

# The root helper is an ELF *executable* shipped inside the APK under the name
# libedgekeys_helper.so (lib prefix + .so suffix are what AGP copies into
# jniLibs/). At runtime RootManager copies it out of nativeLibraryDir (or the
# APK itself) and launches it through Magisk su.
add_executable(edgekeys_helper uinput_keyboard.c)

set_target_properties(edgekeys_helper PROPERTIES
        OUTPUT_NAME edgekeys_helper
        PREFIX lib
        SUFFIX .so)

target_compile_options(edgekeys_helper PRIVATE
        -std=gnu99
        -Wall
        -Wextra
        -O2)
