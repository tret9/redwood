/*
 * Copyright (C) 2026 Square, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package app.cash.redwood.treehouse

import app.cash.redwood.protocol.host.HostProtocol
import app.cash.redwood.protocol.host.ProtocolMismatchHandler
import app.cash.zipline.Zipline
import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.hasMessage
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNull
import com.example.redwood.testapp.treehouse.HostApi
import com.example.redwood.testapp.treehouse.TestAppPresenter
import kotlin.test.Test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** Loaded code that can't become a code session never terminates the host. */
class CodeSessionCreationTest {
  @Test
  fun appServiceCreationFails() = runTest {
    val tester = TreehouseTester(this)
    val spec = RecordingSpec(tester.spec, createFailure = IllegalStateException("create failed"))
    tester.spec = spec
    val treehouseApp = tester.loadApp()
    tester.content(treehouseApp)

    tester.eventLog.takeEvent(
      "test_app.uncaughtException(java.lang.IllegalStateException: create failed)",
      skipOthers = true,
    )
    assertClosed(spec.zipline.await())
    assertThat(treehouseApp.zipline.value).isNull()

    treehouseApp.stop()
    treehouseApp.close()
  }

  /** Creating the session doesn't suspend, so a CancellationException is a failure like any other. */
  @Test
  fun appServiceCreationThrowsCancellationException() = runTest {
    val tester = TreehouseTester(this)
    val spec = RecordingSpec(tester.spec, createFailure = CancellationException("create cancelled"))
    tester.spec = spec
    val treehouseApp = tester.loadApp()
    tester.content(treehouseApp)

    tester.eventLog.takeEvent(
      "test_app.uncaughtException(java.util.concurrent.CancellationException: create cancelled)",
      skipOthers = true,
    )
    assertClosed(spec.zipline.await())
    assertThat(treehouseApp.zipline.value).isNull()

    treehouseApp.stop()
    treehouseApp.close()
  }

  @Test
  fun hostProtocolCreationFails() = runTest {
    val tester = TreehouseTester(this)
    val spec = RecordingSpec(tester.spec)
    tester.spec = spec
    tester.hostProtocolFactory = object : HostProtocol.Factory {
      override fun create(json: Json, mismatchHandler: ProtocolMismatchHandler): HostProtocol {
        throw IllegalStateException("host protocol failed")
      }
    }
    val treehouseApp = tester.loadApp()
    tester.content(treehouseApp)

    tester.eventLog.takeEvent(
      "test_app.uncaughtException(java.lang.IllegalStateException: host protocol failed)",
      skipOthers = true,
    )
    assertClosed(spec.zipline.await())
    assertThat(treehouseApp.zipline.value).isNull()

    treehouseApp.stop()
    treehouseApp.close()
  }

  /** The app is closed while binding services, which code in the zipline thread can't interrupt. */
  @Test
  fun loadFinishesAfterClose() = runTest {
    val tester = TreehouseTester(this)
    val bindServicesGate = CompletableDeferred<Unit>()
    val spec = RecordingSpec(tester.spec, bindServicesGate = bindServicesGate)
    tester.spec = spec
    val treehouseApp = tester.loadApp()
    tester.content(treehouseApp)
    val zipline = spec.zipline.await()

    treehouseApp.close()
    bindServicesGate.complete(Unit)
    testScheduler.advanceUntilIdle()

    // runTest fails if anything was thrown into the app's scope.
    assertClosed(zipline)
    assertThat(spec.createCount).isEqualTo(0)
  }

  private fun assertClosed(zipline: Zipline) {
    assertFailure { zipline.bind<HostApi>("probe", FakeHostApi()) }
      .isInstanceOf<IllegalStateException>()
      .hasMessage("closed")
  }

  /** Delegates to [delegate], records the loaded [Zipline], and can fail or pause loading. */
  private class RecordingSpec(
    private val delegate: TreehouseApp.Spec<TestAppPresenter>,
    private val createFailure: Exception? = null,
    private val bindServicesGate: CompletableDeferred<Unit>? = null,
  ) : TreehouseApp.Spec<TestAppPresenter>() {
    val zipline = CompletableDeferred<Zipline>()
    var createCount = 0

    override val name: String get() = delegate.name
    override val manifestUrl: Flow<String> get() = delegate.manifestUrl
    override val loadCodeFromNetworkOnly: Boolean get() = delegate.loadCodeFromNetworkOnly

    override suspend fun bindServices(
      treehouseApp: TreehouseApp<TestAppPresenter>,
      zipline: Zipline,
    ) {
      delegate.bindServices(treehouseApp, zipline)
      this.zipline.complete(zipline)
      // Like JS work on the zipline thread: closing the app doesn't interrupt it.
      bindServicesGate?.let { withContext(NonCancellable) { it.await() } }
    }

    override fun create(zipline: Zipline): TestAppPresenter {
      createCount++
      createFailure?.let { throw it }
      return delegate.create(zipline)
    }
  }
}
