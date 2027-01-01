package dev.ma3d.android

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.androidgamesdk.GameActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Emulator/device tests for the GameActivity runtime. CI runs these
 * with connectedDebugAndroidTest on an emulator; they verify the
 * activity really is a GameActivity, reaches RESUMED with a live
 * surface, and survives pause/resume and recreation (rotation).
 */
@RunWith(AndroidJUnit4::class)
public class MainActivityTest {
    @Test
    public fun launchesAsGameActivity() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertTrue(activity is GameActivity)
                assertEquals(LifecycleState.RESUMED, activity.runtime.lifecycle)
            }
        }
    }

    @Test
    public fun surfaceBecomesRenderable() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var renderable = false
            // Surface creation is asynchronous; poll briefly.
            repeat(50) {
                scenario.onActivity { activity ->
                    renderable = activity.runtime.canRender
                }
                if (renderable) return@repeat
                Thread.sleep(100)
            }
            assertTrue("surface should become renderable", renderable)
        }
    }

    @Test
    public fun pauseResumeAndRecreate() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            scenario.onActivity { activity ->
                assertTrue(activity.runtime.lifecycle != LifecycleState.RESUMED)
            }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            scenario.onActivity { activity ->
                assertEquals(LifecycleState.RESUMED, activity.runtime.lifecycle)
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals(LifecycleState.RESUMED, activity.runtime.lifecycle)
            }
        }
    }
}
