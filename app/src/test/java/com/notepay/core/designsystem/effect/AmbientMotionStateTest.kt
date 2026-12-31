package com.notepay.core.designsystem.effect

import androidx.lifecycle.Lifecycle
import com.notepay.core.designsystem.component.effect.isAmbientAnimationActive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbientMotionStateTest {

    @Test
    fun activeOnlyWhenStartedOrResumedAndReducedMotionIsOff() {
        assertFalse(isAmbientAnimationActive(reducedMotion = false, lifecycleState = Lifecycle.State.DESTROYED))
        assertFalse(isAmbientAnimationActive(reducedMotion = false, lifecycleState = Lifecycle.State.INITIALIZED))
        assertFalse(isAmbientAnimationActive(reducedMotion = false, lifecycleState = Lifecycle.State.CREATED))
        assertTrue(isAmbientAnimationActive(reducedMotion = false, lifecycleState = Lifecycle.State.STARTED))
        assertTrue(isAmbientAnimationActive(reducedMotion = false, lifecycleState = Lifecycle.State.RESUMED))
    }

    @Test
    fun alwaysInactiveWhenReducedMotionIsEnabled() {
        Lifecycle.State.entries.forEach { state ->
            assertFalse(
                "Expected ambient motion inactive for state=$state when reducedMotion=true",
                isAmbientAnimationActive(reducedMotion = true, lifecycleState = state),
            )
        }
    }
}
