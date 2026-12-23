cmake_minimum_required(VERSION 3.22.1)
project(edgekeys_helper_proj C)

# The root helper is a plain C executable. It is named "libedgekeys_helper.so"
# (PREFIX lib + SUFFIX .so) so that AGP packages it into the APK like a native
# library: the installer then places it in applicationInfo.nativeLibraryDir,
# from where the app launches it through Magisk su (see RootManager.kt).

add_executable(edgekeys_helper uinput_keyboard.c)

set_target_properties(edgekeys_helper PROPERTIES
        PREFIX "lib"
        SUFFIX ".so")

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

target_compile_options(edgekeys_helper PRIVATE -Os -Wall -Wextra)
