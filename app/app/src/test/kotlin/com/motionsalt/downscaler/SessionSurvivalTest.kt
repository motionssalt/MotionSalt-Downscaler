package com.motionsalt.downscaler

import android.app.Application
import com.motionsalt.core.Job
import com.motionsalt.core.Pairing
import com.motionsalt.core.PersistedSessionState
import com.motionsalt.core.Protocol
import com.motionsalt.core.SessionStateStore
import com.motionsalt.downscaler.data.Phase
import com.motionsalt.downscaler.data.SessionRepository
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionSurvivalTest {
    @Test
    fun persistedJobsAndPairingSurviveAppRestart() {
        val app: Application = RuntimeEnvironment.getApplication()
        SessionRepository.startService = false
        SessionRepository.init(app)

        val code = Protocol.encode(Pairing("https://127.0.0.1:9", "tok_survival_1234", "sess_surv"))
        val store = SessionStateStore(File(app.filesDir, "session_state.json"))
        store.save(
            PersistedSessionState(
                pairingCode = code,
                sessionActive = true,
                selectedJobId = "job_9",
                jobs = listOf(Job(id = "job_9", state = "running", title = "Show Ep 1", pct = 64.0)),
                updatedAtMs = System.currentTimeMillis(),
            ),
        )

        SessionRepository.restoreOnStartup()
        val state = SessionRepository.state.value
        assertEquals(1, state.jobs?.size)
        assertEquals("job_9", state.jobs?.first()?.id)
        assertTrue(state.phase == Phase.Connecting || state.phase == Phase.Connected || state.phase == Phase.None)
    }
}
