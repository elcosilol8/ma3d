package dev.ma3d.android

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Emulator verification that MainActivity really feeds the pure
 * [LifecycleCoordinator]: launch reaches RESUMED with a directive,
 * backgrounding pauses and requests a state save, recreation (rotation /
 * process-death style) resumes again, and trim-memory mapping matches
 * the platform constants. Runs in CI via connectedDebugAndroidTest;
 * a physical device remains unverified until one is attached.
 */
@RunWith(AndroidJUnit4::class)
public class LifecycleCoordinatorInstrumentedTest {
    @Test
    public fun launchFeedsCoordinatorToResumed() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(CoordinatorPhase.RESUMED, activity.lifecycleCoordinator.phase)
                assertTrue(activity.lifecycleCoordinator.resumeCount >= 1)
                assertNotNull(activity.lastDirective)
            }
        }
    }

    @Test
    public fun backgroundAndForegroundCycle() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity { activity ->
                assertTrue(activity.lifecycleCoordinator.pauseCount >= 1)
                assertTrue(activity.lifecycleCoordinator.phase != CoordinatorPhase.RESUMED)
                assertFalse(activity.lastDirective?.runFrameLoop ?: true)
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity { activity ->
                assertEquals(CoordinatorPhase.RESUMED, activity.lifecycleCoordinator.phase)
            }
        }
    }

    @Test
    public fun recreateResumesWithFreshCoordinator() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals(CoordinatorPhase.RESUMED, activity.lifecycleCoordinator.phase)
                assertEquals(0, activity.lifecycleCoordinator.ignoredAfterDestroy)
            }
        }
    }

    @Test
    public fun surfaceSizeReachesCoordinator() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var sized = false
            repeat(50) {
                scenario.onActivity { activity ->
                    sized = activity.lifecycleCoordinator.surfaceAlive &&
                        activity.lifecycleCoordinator.surfaceWidthPx > 0 &&
                        activity.lifecycleCoordinator.surfaceHeightPx > 0
                }
                if (sized) return@repeat
                Thread.sleep(100)
            }
            assertTrue("surface size should reach the coordinator", sized)
        }
    }

    @Test
    public fun trimMappingMatchesPlatformConstants() {
        val coordinator = LifecycleCoordinator()
        assertEquals(
            TrimSeverity.CRITICAL,
            coordinator.severityForTrimLevel(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL),
        )
        assertEquals(
            TrimSeverity.MODERATE,
            coordinator.severityForTrimLevel(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE),
        )
        assertEquals(TrimSeverity.NONE, coordinator.severityForTrimLevel(0))
    }
}
