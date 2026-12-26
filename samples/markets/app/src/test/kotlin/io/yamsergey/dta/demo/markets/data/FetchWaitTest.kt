package io.yamsergey.dta.demo.markets.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** A state that has not started yet is not a finished load: the call is only queued when load() returns. */
@OptIn(ExperimentalCoroutinesApi::class)
class FetchWaitTest {
  private val state = MutableStateFlow(Fetch<String>())

  @Test fun finishedWaitsForACallThatHasNotStartedYet() = runTest {
    val waiter = async { state.finished() }
    runCurrent()
    assertFalse(waiter.isCompleted)
    state.value = Fetch(running = true)
    runCurrent()
    assertFalse(waiter.isCompleted)
    state.value = Fetch(data = "pairs")
    assertEquals("pairs", waiter.await().data)
  }

  @Test fun arrivedWaitsPastAFailureForTheData() = runTest {
    state.value = Fetch(error = FetchError(io.yamsergey.dta.demo.markets.core.Failure.Kind.HTTP, 503, null, "GET", 1, 1))
    assertEquals(503, state.finished().error?.status)
    val waiter = async { state.arrived() }
    runCurrent()
    assertFalse(waiter.isCompleted)
    state.value = Fetch(data = "pairs")
    assertEquals("pairs", waiter.await())
  }
}
