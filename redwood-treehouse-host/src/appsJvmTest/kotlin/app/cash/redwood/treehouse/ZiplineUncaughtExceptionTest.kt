package app.cash.redwood.treehouse

import app.cash.zipline.EngineApi
import assertk.assertThat
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import kotlin.test.Test
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

/**
 * A failure escaping a running session's Zipline coroutine scope (such as a `setTimeout`
 * callback) ends that session and notifies its listener. The host application keeps running.
 */
@OptIn(EngineApi::class)
class ZiplineUncaughtExceptionTest {
  @Test
  fun ziplineUncaughtExceptionStopsTheRunningSession() = runTest {
    val tester = TreehouseTester(this)
    val treehouseApp = tester.loadApp()
    val content = tester.content(treehouseApp)
    val view = tester.view()

    content.bind(view)
    content.awaitContent(1)

    // A timer whose callback throws is scheduled on the Zipline's own coroutine scope. It fires
    // after the host turn that scheduled it has returned, so Zipline reports the failure through
    // its EventListener, which Treehouse routes to the active session.
    treehouseApp.zipline.value!!.jsEngine.evaluate(
      """
      setTimeout(function() {
        throw new Error('timer from a running session exploded');
      }, 100);
      """.trimIndent(),
    )

    // The session's listener is notified with the failure.
    var uncaughtEvent: String? = null
    while (uncaughtEvent == null) {
      val event = tester.eventLog.takeEvent()
      if ("test_app.uncaughtException(" in event) uncaughtEvent = event
    }
    assertThat(uncaughtEvent!!.contains("timer from a running session exploded")).isTrue()

    val state = content.state.first { it.uncaughtException != null }
    assertThat(state.uncaughtException).isNotNull()
    assertThat(
      state.uncaughtException!!.message!!.contains("timer from a running session exploded"),
    ).isTrue()
    // The content is detached: the crashed binding was cancelled.
    assertThat(state.attached).isFalse()

    // The session stopped and its engine was closed.
    assertThat(treehouseApp.zipline.value).isNull()
    // The host app is still alive.
    assertThat(tester.hostApi).isNotNull()

    treehouseApp.stop()
    treehouseApp.close()
  }
}
