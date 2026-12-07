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

import app.cash.redwood.leaks.LeakDetector
import app.cash.zipline.Zipline
import app.cash.zipline.loader.LoaderEventListener
import app.cash.zipline.loader.ManifestVerifier
import app.cash.zipline.loader.ZiplineHttpClient
import assertk.assertThat
import assertk.assertions.isTrue
import com.example.redwood.testapp.protocol.host.TestSchemaHostProtocol
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.IOException

/**
 * Closing an app while its code loads must close the load's [Zipline] on the Zipline thread. This
 * runs on real dispatchers because it's about their shutdown.
 */
abstract class AbstractCloseDuringLoadTest {
  abstract val ioDispatcher: CoroutineDispatcher

  abstract fun newTreehouseDispatchers(): TreehouseDispatchers

  /** Runs [block] off the UI thread, which must keep executing tasks. */
  abstract fun runWithUi(block: suspend () -> Unit)

  @Test
  fun closeDuringDownload() = runWithUi {
    val app = LoadingApp(download = { awaitCancellation() })
    app.start()
    app.downloadStarted.await()
    app.close()
    app.assertZiplineClosed()
  }

  @Test
  fun closeWhenDownloadFails() = runWithUi {
    lateinit var app: LoadingApp
    app = LoadingApp(
      download = { url ->
        if (!url.endsWith("a.zipline")) awaitCancellation()
        app.downloadStarted.await()
        throw IOException("boom")
      },
      onDownloadFailed = { app.closeAsync() },
    )
    app.start()
    app.assertZiplineClosed()
  }

  @Test
  fun closeAfterRestartDuringDownload() = runWithUi {
    val app = LoadingApp(download = { awaitCancellation() }, expectedZiplines = 2)
    app.start()
    app.downloadStarted.await()
    app.stopAndStart()
    app.close()
    app.assertZiplineClosed()
  }

  @Test
  fun closeDuringDownloadAfterAppScopeIsCancelled() = runWithUi {
    val app = LoadingApp(download = { awaitCancellation() })
    app.start()
    app.downloadStarted.await()
    app.appScope.cancel()
    app.close()
    app.assertZiplineClosed()
  }

  /** The session exists, but the UI thread hasn't received it yet. */
  @Test
  fun closeWhileSessionIsCreated() = runWithUi {
    lateinit var app: LoadingApp
    app = LoadingApp(
      modules = listOf(),
      onCreate = {
        runBlocking {
          app.close()
          delay(100.milliseconds) // Enough for close() to shut down the dispatchers.
        }
      },
    )
    app.start()
    app.assertZiplineClosed()
  }

  private inner class LoadingApp(
    modules: List<String> = listOf("a", "b", "c"),
    private val download: suspend (url: String) -> ByteString = { error("unexpected download") },
    private val onDownloadFailed: () -> Unit = {},
    private val onCreate: () -> Unit = {},
    private val expectedZiplines: Int = 1,
  ) {
    val downloadStarted = CompletableDeferred<Unit>()
    private val dispatchersClosed = CompletableDeferred<Unit>()

    private val realDispatchers = newTreehouseDispatchers()
    private val dispatchers = object : TreehouseDispatchers by realDispatchers {
      override fun close() {
        realDispatchers.close()
        dispatchersClosed.complete(Unit)
      }
    }
    val appScope = CoroutineScope(SupervisorJob() + dispatchers.ui)

    /** Confined to the Zipline thread, except for the Ziplines that tests are to detect. */
    private var openCount = 0
    private var createdCount = 0
    private val allClosed = CompletableDeferred<Boolean>()

    private val manifest = modules.joinToString(
      prefix = """{"unsigned":{},"modules":{""",
      postfix = """},"mainModuleId":"./a.js"}""",
    ) {
      """"./$it.js":{"url":"$it.zipline","sha256":"${"00".repeat(32)}","dependsOnIds":[]}"""
    }

    private val factory = RealTreehouseApp.Factory(
      platform = object : TreehousePlatform {
        override fun newCache(
          name: String,
          maxSizeInBytes: Long,
          loaderEventListener: LoaderEventListener,
        ) = error("unexpected call")

        override fun newDispatchers(applicationName: String) = dispatchers
      },
      httpClient = object : ZiplineHttpClient() {
        override suspend fun download(
          url: String,
          requestHeaders: List<Pair<String, String>>,
        ): ByteString {
          if (url.endsWith(".json")) return manifest.encodeUtf8()
          return withContext(ioDispatcher) {
            downloadStarted.complete(Unit)
            download.invoke(url)
          }
        }
      },
      frameClockFactory = object : FrameClock.Factory {
        override fun create(scope: CoroutineScope, dispatchers: TreehouseDispatchers) = error("unexpected call")
      },
      manifestVerifier = ManifestVerifier.NO_SIGNATURE_CHECKS,
      embeddedFileSystem = null,
      embeddedDir = null,
      cacheName = "cache",
      cacheMaxSizeInBytes = 0L,
      ziplineLoaderDispatcher = Dispatchers.Default,
      loaderEventListener = LoaderEventListener.None,
      concurrentDownloads = 3,
      stateStore = MemoryStateStore(),
      leakDetector = LeakDetector.none(),
      hostProtocolFactory = TestSchemaHostProtocol,
    )

    private val spec = object : TreehouseApp.Spec<FakeAppService>() {
      override val name get() = "test_app"
      override val manifestUrl = flowOf("http://example.com/manifest.zipline.json")
      override val loadCodeFromNetworkOnly get() = true

      override suspend fun bindServices(
        treehouseApp: TreehouseApp<FakeAppService>,
        zipline: Zipline,
      ) {
      }

      override fun create(zipline: Zipline): FakeAppService {
        onCreate()
        return FakeAppService("app", zipline.json, EventLog())
      }
    }

    private val eventListenerFactory = object : EventListener.Factory {
      override fun create(app: TreehouseApp<*>, manifestUrl: String?) = object : EventListener() {
        override fun ziplineCreated(zipline: Zipline) {
          openCount++
          createdCount++
        }

        override fun codeUnloaded() {
          openCount--
          val onZiplineThread = runCatching { dispatchers.checkZipline() }.isSuccess
          when {
            !onZiplineThread -> allClosed.complete(false)
            openCount == 0 && createdCount == expectedZiplines -> allClosed.complete(true)
          }
        }

        override fun downloadFailed(url: String, exception: Exception, startValue: Any?) {
          this@LoadingApp.onDownloadFailed()
        }
      }

      override fun close() {
      }
    }

    private val app = factory.create(appScope, spec, eventListenerFactory)

    suspend fun start() = withContext(dispatchers.ui) { app.start() }

    /** Returns when the new load's Zipline exists. */
    suspend fun stopAndStart() {
      withContext(dispatchers.ui) {
        app.stop()
        app.start()
      }
      withTimeout(5.seconds) {
        while (withContext(dispatchers.zipline) { createdCount } < 2) delay(5.milliseconds)
      }
    }

    suspend fun close() = withContext(dispatchers.ui) { app.close() }

    fun closeAsync() {
      appScope.launch(dispatchers.ui, start = CoroutineStart.ATOMIC) { app.close() }
    }

    suspend fun assertZiplineClosed() {
      withTimeout(5.seconds) {
        assertThat(allClosed.await(), "closed on the Zipline thread").isTrue()
        dispatchersClosed.await()
      }
    }
  }
}
