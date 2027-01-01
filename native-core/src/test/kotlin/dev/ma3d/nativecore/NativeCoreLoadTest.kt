package dev.ma3d.nativecore

import java.io.File
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Loader contract tests. The full JNI round-trip runs where the
 * native library was built (CI native jobs / local cargo build) via
 * the `ma3d.native.lib` system property; without it, loading must
 * fail as a typed result, never throw (fallback to Kotlin core).
 */
public class NativeCoreLoadTest {
    @Test
    public fun missingLibraryIsTypedFailure() {
        val result = NativeCore.load("/nonexistent/libma3d_native.so")
        val failed = assertIs<NativeLoadResult.Failed>(result)
        assertTrue(failed.reason.contains("not found"), failed.reason)
    }

    @Test
    public fun builtLibraryLoadsAndAnswers() {
        val path = System.getProperty("ma3d.native.lib") ?: return
        assertTrue(File(path).isFile, path)
        val ok = assertIs<NativeLoadResult.Ok>(NativeCore.load(path))
        assertTrue(ok.core.abiVersion > 0)
    }
}
