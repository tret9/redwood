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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate

@OptIn(ExperimentalCoroutinesApi::class)
class IosCloseDuringLoadTest : AbstractCloseDuringLoadTest() {
  override val ioDispatcher get() = Dispatchers.IO

  override fun newTreehouseDispatchers(): TreehouseDispatchers = IosTreehouseDispatchers("test_app")

  override fun runWithUi(block: suspend () -> Unit) {
    val result = CoroutineScope(Dispatchers.Default).async { block() }
    while (!result.isCompleted) {
      NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.01))
    }
    result.getCompletionExceptionOrNull()?.let { throw it }
  }
}
