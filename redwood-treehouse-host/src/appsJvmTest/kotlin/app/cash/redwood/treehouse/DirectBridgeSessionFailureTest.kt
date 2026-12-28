package app.cash.redwood.treehouse

import app.cash.zipline.DirectChangeSink
import app.cash.zipline.EngineApi
import assertk.assertThat
import assertk.assertions.isFalse
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import kotlin.test.Test
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement

/**
 * A direct-bridge change delivery failure during a running session ends that session and notifies
 * its listener. The host application keeps running.
 */
@OptIn(EngineApi::class)
class DirectBridgeSessionFailureTest {
  @Test
  fun directBridgeFailureDuringTimerStopsTheRunningSession() = runTest {
    val tester = TreehouseTester(this)
    val treehouseApp = tester.loadApp()
    val content = tester.content(treehouseApp)
    val view = tester.view()

    content.bind(view)
    content.awaitContent(1)

    val zipline = treehouseApp.zipline.value!!
    zipline.jsEngine.directChangeSink = object : DirectChangeSink {
      override fun createCreate(id: Int, tag: Int) = throw IllegalStateException("sink refused")
      override fun createPropertyChange(id: Int, widgetTag: Int, propertyTag: Int, value: JsonElement) = Unit
      override fun createModifierChange(id: Int, elements: List<Pair<Int, JsonElement>>) = Unit
      override fun createAdd(id: Int, childrenTag: Int, childId: Int, index: Int) = Unit
      override fun createRemove(id: Int, childrenTag: Int, index: Int, detach: Boolean) = Unit
      override fun createMove(id: Int, childrenTag: Int, fromIndex: Int, toIndex: Int, count: Int) = Unit
      override fun createBridgeChange(id: Int, wrapped: Any?) = Unit
      override fun setRemoveDetach(index: Int) = Unit
      override fun sendBatch() = Unit
      override fun sendChanges() = Unit
    }
    zipline.jsEngine.initDirectChangesChannel()

    zipline.jsEngine.evaluate(
      """
      setTimeout(function() {
        globalThis.app_cash_redwood_directSendChanges.appendCreate(1, 1);
        globalThis.app_cash_redwood_directSendChanges.finishChanges();
      }, 100);
      """.trimIndent(),
    )

    var uncaughtEvent: String? = null
    while (uncaughtEvent == null) {
      val event = tester.eventLog.takeEvent()
      if ("test_app.uncaughtException(" in event) uncaughtEvent = event
    }
    assertThat(uncaughtEvent!!.contains("sink refused")).isTrue()

    val state = content.state.first { it.uncaughtException != null }
    assertThat(state.uncaughtException).isNotNull()
    assertThat(state.attached).isFalse()

    assertThat(treehouseApp.zipline.value).isNull()
    assertThat(tester.hostApi).isNotNull()

    treehouseApp.stop()
    treehouseApp.close()
  }
}
