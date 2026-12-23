# Builds the EdgeKeys root helper as a plain ELF *executable*, but names it
# "libedgekeys_helper.so" (lib prefix + .so suffix) so the Android Gradle
# Plugin packages it like a native library:
#   1. AGP packs the target output into the APK under lib/<abi>/;
#   2. with useLegacyPackaging=true it is extracted to nativeLibraryDir,
#      where RootManager can hand it to Magisk su for exec().
# Two independent packaging paths are deliberately provided, because AGP's
# CMake model does not always pick up executable targets:
#   a. the target output itself (named lib*.so, so AGP treats it as a native
#      library when its model does include it);
#   b. edgekeys_bootstrap - a real shared-library target, which AGP always
#      builds and packages - whose POST_BUILD step copies the helper binary
#      into app/src/main/jniLibs/<abi>/, a default AGP jniLibs source
#      directory.
# The identical bytes that may arrive through both paths are deduped by
# packaging.jniLibs.pickFirsts in app/build.gradle. The staged copy under
# src/main/jniLibs is generated at build time and git-ignored (see
# .gitignore).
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

# Real shared-library target: AGP reliably builds and packages shared
# libraries, and the dependency drags the helper executable along so both
# artifacts are always produced by the same CMake run. bootstrap.c is a
# no-op marker library.
add_library(edgekeys_bootstrap SHARED
        bootstrap.c)

add_dependencies(edgekeys_bootstrap
        edgekeys_helper)

# Stage the helper executable into the module's default jniLibs source
# directory so it lands in the APK even if AGP ignores executable targets in
# its CMake model. ANDROID_ABI is provided by the NDK toolchain for each
# per-ABI CMake run.
add_custom_command(TARGET edgekeys_bootstrap POST_BUILD
        COMMAND ${CMAKE_COMMAND} -E make_directory
                "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}"
        COMMAND ${CMAKE_COMMAND} -E copy
                "$<TARGET_FILE:edgekeys_helper>"
                "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libedgekeys_helper.so"
        COMMENT "Staging edgekeys helper into src/main/jniLibs/${ANDROID_ABI}")
