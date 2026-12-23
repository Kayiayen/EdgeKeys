/*
 * No-op placeholder library. The Android Gradle Plugin only reliably builds
 * *shared-library* targets from its CMake build graph, so this tiny library
 * exists purely to guarantee that the edgekeys_helper executable target is
 * compiled too (add_dependencies in CMakeLists.txt). Its POST_BUILD step
 * copies the helper into app/src/main/jniLibs/<abi>/libedgekeys_helper.so.
 */
int edgekeys_bootstrap_marker(void) {
    return 42;
}
