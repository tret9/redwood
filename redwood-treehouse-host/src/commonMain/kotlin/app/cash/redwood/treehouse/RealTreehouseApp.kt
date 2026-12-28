/*
 * Copyright (C) 2022-2026 Square, Inc.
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
import app.cash.redwood.protocol.host.HostProtocol
import app.cash.zipline.EventListener as ZiplineEventListener
import app.cash.zipline.Zipline
import app.cash.zipline.loader.LoadResult
import app.cash.zipline.loader.LoaderEventListener
import app.cash.zipline.loader.ManifestVerifier
import app.cash.zipline.loader.ZiplineHttpClient
import app.cash.zipline.loader.ZiplineLoader
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path

internal class RealTreehouseApp<A : AppService> private constructor(
  private val factory: Factory,
  private val appScope: CoroutineScope,
  spec: Spec<A>,
  override val dispatchers: TreehouseDispatchers,
  eventListenerFactory: EventListener.Factory,
  private val leakDetector: LeakDetector,
  private val hostProtocolFactory: HostProtocol.Factory,
) : TreehouseApp<A>() {
  /** This property is confined to [TreehouseDispatchers.ui]. */
  private var closed = false

  /** Non-null until this app is closed. This property is confined to [TreehouseDispatchers.ui]. */
  private var eventListenerFactory: EventListener.Factory? = eventListenerFactory

  private val codeHost = object : CodeHost<A>(
    dispatchers = dispatchers,
    appScope = appScope,
    stateStore = factory.stateStore,
    eventListenerFactory = eventListenerFactory,
  ) {
    override fun codeUpdatesFlow(
      eventListenerFactory: EventListener.Factory,
    ): Flow<CodeSession<A>> {
      return ziplineFlow(eventListenerFactory).mapNotNull { loadResult ->
        when (loadResult) {
          is LoadResult.Failure -> {
            null // EventListener already notified.
          }

          is LoadResult.Success -> {
            createCodeSessionOrNull(loadResult.zipline)
          }
        }
      }
    }

    override fun codeUpdatesFailed(
      eventListenerFactory: EventListener.Factory,
      exception: Throwable,
    ) {
      eventListenerFactory.create(this@RealTreehouseApp, null).uncaughtException(exception)
    }
  }

  /** Written on [TreehouseDispatchers.ui] by [close]; also read on [TreehouseDispatchers.zipline]. */
  @Volatile
  private var spec: Spec<A>? = spec

  override val name: String = spec.name

  override val zipline: StateFlow<Zipline?>
    get() = codeHost.zipline

  override fun createContent(source: TreehouseContentSource<A>): Content {
    start()

    val spec = this.spec ?: error("closed")
    return TreehouseAppContent(
      codeHost = codeHost,
      dispatchers = dispatchers,
      source = source,
      leakDetector = leakDetector,
      directEventsEnabled = spec.directEventsEnabled,
    )
  }

  override fun start() {
    codeHost.start()
  }

  override fun stop() {
    codeHost.stop()
  }

  override fun restart() {
    codeHost.restart()
  }

  /**
   * Continuously polls for updated code, and emits a new [LoadResult] instance when new code is
   * found.
   */
  private fun ziplineFlow(
    eventListenerFactory: EventListener.Factory,
  ): Flow<LoadResult> {
    val spec = spec ?: error("closed")
    var loader = ZiplineLoader(
      dispatcher = dispatchers.zipline,
      manifestVerifier = factory.manifestVerifier,
      httpClient = factory.httpClient,
    )

    loader.concurrentDownloads = factory.concurrentDownloads

    // Adapt [EventListener.Factory] to a [ZiplineEventListener.Factory]
    val ziplineEventListenerFactory = ZiplineEventListener.Factory { _, manifestUrl ->
      val eventListener = eventListenerFactory.create(this@RealTreehouseApp, manifestUrl)
      val eventPublisher = RealEventPublisher(eventListener)
      eventPublisher.ziplineUncaughtExceptionHandler = { zipline, exception ->
        val session = eventPublisher.codeSession
        if (session != null && session.zipline === zipline) {
          session.handleUncaughtException(exception)
        } else {
          // No session is running yet: report the failure and stop the engine so it cannot keep
          // executing after its scope died.
          eventPublisher.onUncaughtException(exception)
          appScope.launch(dispatchers.zipline, start = CoroutineStart.ATOMIC) {
            zipline.close()
          }
        }
      }
      eventPublisher.ziplineEventListener
    }
    loader = loader.withEventListenerFactory(ziplineEventListenerFactory)

    if (!spec.loadCodeFromNetworkOnly) {
      loader = loader.withCache(
        cache = factory.cache.value,
        cacheDispatcher = factory.ziplineLoaderDispatcher.limitedParallelism(1),
      )

      if (factory.embeddedFileSystem != null && factory.embeddedDir != null) {
        loader = loader.withEmbedded(
          embeddedFileSystem = factory.embeddedFileSystem,
          embeddedDir = factory.embeddedDir,
        )
      }
    }

    // The loader closes a Zipline that fails to load, but not one whose result can't be delivered
    // because collection was cancelled. Close that one here. Confined to TreehouseDispatchers.zipline.
    var undelivered: Zipline? = null
    return loader.load(
      applicationName = spec.name,
      manifestUrlFlow = spec.manifestUrl,
      serializersModule = spec.serializersModule,
      freshnessChecker = spec.freshnessChecker,
    ) { zipline ->
      undelivered = zipline
      spec.bindServices(this, zipline)
    }
      .onEach { undelivered = null }
      .onCompletion {
        undelivered?.close()
        undelivered = null
      }
  }

  /**
   * Returns null without starting a session if this app was closed while [zipline] loaded, or if
   * creating the session fails. In both cases [zipline] is closed, and a failure is reported to the
   * load's event listener as an uncaught exception. Called on [TreehouseDispatchers.zipline].
   */
  private fun createCodeSessionOrNull(zipline: Zipline): ZiplineCodeSession<A>? {
    val spec = spec
    if (spec == null) {
      zipline.close()
      return null
    }
    // This doesn't suspend, so a CancellationException here is a failure to create the session,
    // not a cancellation of the caller: it is reported like any other failure.
    return try {
      createCodeSession(zipline, spec)
    } catch (e: Exception) {
      zipline.close()
      (zipline.eventListener as? RealEventPublisher.ZiplineEventListener)
        ?.eventPublisher
        ?.onUncaughtException(e)
      null
    }
  }

  private fun createCodeSession(zipline: Zipline, spec: Spec<A>): ZiplineCodeSession<A> {
    val appService = spec.create(zipline)

    // Extract the RealEventPublisher() created in ziplineFlow().
    val eventListener = zipline.eventListener as RealEventPublisher.ZiplineEventListener
    val eventPublisher = eventListener.eventPublisher

    val hostProtocol = hostProtocolFactory.create(
      json = zipline.json,
      mismatchHandler = eventPublisher.widgetProtocolMismatchHandler,
    )

    return ZiplineCodeSession(
      dispatchers = dispatchers,
      eventPublisher = eventPublisher,
      frameClockFactory = factory.frameClockFactory,
      appService = appService,
      zipline = zipline,
      appScope = appScope,
      leakDetector = leakDetector,
      hostProtocol = hostProtocol,
    ).also {
      eventPublisher.codeSession = it
    }
  }

  override fun close() {
    dispatchers.checkUi()

    closed = true
    spec = null
    codeHost.close()
    eventListenerFactory?.close()
    eventListenerFactory = null
    val session = codeHost.codeSession
    stop()
    appScope.launch(dispatchers.ui, start = CoroutineStart.ATOMIC) {
      try {
        // Ziplines must be closed on dispatchers.zipline, even if appScope is canceled. Await the
        // one that was loading, then the one that was running.
        withContext(NonCancellable) {
          codeHost.awaitCodeUpdatesStopped()
          session?.ziplineStopJob?.join()
        }
      } finally {
        dispatchers.close()
      }
    }
  }

  class Factory internal constructor(
    private val platform: TreehousePlatform,
    internal val httpClient: ZiplineHttpClient,
    internal val frameClockFactory: FrameClock.Factory,
    internal val manifestVerifier: ManifestVerifier,
    internal val embeddedFileSystem: FileSystem?,
    internal val embeddedDir: Path?,
    private val cacheName: String,
    private val cacheMaxSizeInBytes: Long,
    internal val ziplineLoaderDispatcher: CoroutineDispatcher,
    private val loaderEventListener: LoaderEventListener,
    internal val concurrentDownloads: Int,
    internal val stateStore: StateStore,
    private val leakDetector: LeakDetector,
    private val hostProtocolFactory: HostProtocol.Factory,
  ) : TreehouseApp.Factory {
    /** This is lazy to avoid initializing the cache on the thread that creates this launcher. */
    internal val cache = lazy {
      platform.newCache(
        name = cacheName,
        maxSizeInBytes = cacheMaxSizeInBytes,
        loaderEventListener = loaderEventListener,
      )
    }

    override fun <A : AppService> create(
      appScope: CoroutineScope,
      spec: Spec<A>,
      eventListenerFactory: EventListener.Factory,
    ): TreehouseApp<A> = RealTreehouseApp(
      factory = this,
      appScope = appScope,
      spec = spec,
      dispatchers = platform.newDispatchers(spec.name),
      eventListenerFactory = eventListenerFactory,
      leakDetector = leakDetector,
      hostProtocolFactory = hostProtocolFactory,
    )

    override fun close() {
      if (cache.isInitialized()) {
        cache.value.close()
      }
    }
  }
}
