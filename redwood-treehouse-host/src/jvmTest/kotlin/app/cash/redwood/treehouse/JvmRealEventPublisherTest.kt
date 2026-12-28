package app.cash.redwood.treehouse

import app.cash.zipline.Zipline
import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher

/** A Zipline scope failure is routed to the publisher's handler, or the listener when unset. */
@OptIn(ExperimentalCoroutinesApi::class)
class JvmRealEventPublisherTest {
  private val uncaught = mutableListOf<Throwable>()

  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher()
  private val zipline = Zipline.create(dispatcher)

  private val eventPublisher = RealEventPublisher(
    object : EventListener() {
      override fun uncaughtException(exception: Throwable) {
        uncaught += exception
      }
    },
  )

  private val ziplineEventListener =
    eventPublisher.ziplineEventListener as RealEventPublisher.ZiplineEventListener

  @AfterTest
  fun tearDown() {
    zipline.close()
  }

  @Test
  fun ziplineUncaughtExceptionUsesHandlerWhenSet() {
    val seen = mutableListOf<String>()
    eventPublisher.ziplineUncaughtExceptionHandler = { _, exception ->
      seen += exception.message!!
    }

    ziplineEventListener.uncaughtException(zipline, IllegalStateException("boom"))

    assertThat(seen).isEqualTo(listOf("boom"))
    assertThat(uncaught).isEmpty()
  }

  @Test
  fun ziplineUncaughtExceptionReportsToListenerWhenHandlerUnset() {
    ziplineEventListener.uncaughtException(zipline, IllegalStateException("boom"))

    assertThat(uncaught.map { it.message }).isEqualTo(listOf("boom"))
  }
}
