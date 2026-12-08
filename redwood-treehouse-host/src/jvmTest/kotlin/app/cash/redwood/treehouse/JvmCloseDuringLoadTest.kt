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

import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking

/** Uses the same Zipline executor as `AndroidTreehouseDispatchers`. */
class JvmCloseDuringLoadTest : AbstractCloseDuringLoadTest() {
  private val uiExecutor = Executors.newSingleThreadExecutor()

  override val ioDispatcher get() = Dispatchers.IO

  override fun newTreehouseDispatchers() = object : TreehouseDispatchers {
    private var ziplineThread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { runnable ->
      Thread(null, runnable, "Treehouse test_app", ZIPLINE_THREAD_STACK_SIZE.toLong())
        .also { ziplineThread = it }
    }

    override val ui = uiExecutor.asCoroutineDispatcher()
    override val zipline = executor.asCoroutineDispatcher()

    override fun checkUi() {
    }

    override fun checkZipline() {
      check(Thread.currentThread() == ziplineThread)
    }

    override fun close() {
      executor.shutdown()
    }
  }

  override fun runWithUi(block: suspend () -> Unit) {
    try {
      runBlocking { block() }
    } finally {
      uiExecutor.shutdown()
    }
  }
}
