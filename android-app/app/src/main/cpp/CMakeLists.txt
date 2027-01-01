# Ma3d Android native library (libmain.so).
#
# GameActivity (androidx.games:games-activity) cannot run without a
# native library: GameActivity.onCreate loads the library named by the
# android.app.lib_name manifest meta-data and calls the JNI entry
# point initializeNativeCode, throwing UnsatisfiedLinkError when the
# library is missing. This target provides that library: a minimal
# android_main (main.cpp) linked against the prefab
# game-activity_static module shipped inside the AAR, which contains
# the JNI implementation and the native_app_glue. The engine logic is
# Kotlin today; the native GPU presenter will grow in this library.
cmake_minimum_required(VERSION 3.22.1)
project(ma3d_android_main)

find_package(game-activity REQUIRED CONFIG)

add_library(main SHARED main.cpp)

target_link_libraries(main
    game-activity::game-activity_static
    android
    log)

# The JNI entry points are referenced only from Java, so the linker
# would otherwise drop the static-library object that defines them
# (same reason NDK NativeActivity samples force ANativeActivity_onCreate
# to stay). Marking the symbol undefined pulls that object in.
target_link_options(main PRIVATE
    "-Wl,--undefined=Java_com_google_androidgamesdk_GameActivity_initializeNativeCode")
