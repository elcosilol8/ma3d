// Minimal native entry point for Ma3d's GameActivity.
//
// GameActivity requires a native library: its onCreate loads
// libmain.so and calls initializeNativeCode, which starts this
// android_main on the native_app_glue thread. The engine itself runs
// in Kotlin (MainActivity/AndroidRuntime drive the surface, frame
// loop and input), so for now the native thread only pumps glue
// events until the activity is destroyed. Returning early would make
// the glue finish the activity, so the loop must run for the whole
// activity lifetime. The native GPU presenter will take over this
// loop when it lands.
#include <game-activity/native_app_glue/android_native_app_glue.h>

extern "C" void android_main(struct android_app* app) {
    while (!app->destroyRequested) {
        int events = 0;
        struct android_poll_source* source = nullptr;
        // Block until the glue delivers a lifecycle/input event; the
        // Kotlin side owns rendering, so there is nothing to poll for.
        if (ALooper_pollOnce(-1, nullptr, &events,
                             reinterpret_cast<void**>(&source)) >= 0 &&
            source != nullptr) {
            source->process(app, source);
        }
        // Input is consumed on the Java side (MainActivity touch,
        // key and motion overrides); drop the native copies so the
        // glue buffers do not grow unbounded.
        struct android_input_buffer* input = android_app_swap_input_buffers(app);
        if (input != nullptr) {
            android_app_clear_motion_events(input);
            android_app_clear_key_events(input);
        }
    }
}
