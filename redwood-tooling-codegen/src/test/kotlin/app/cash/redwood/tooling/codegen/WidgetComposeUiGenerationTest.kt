/*
 * Copyright (C) 2021 Square, Inc.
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
package app.cash.redwood.tooling.codegen

import app.cash.redwood.schema.Property
import app.cash.redwood.schema.Schema
import app.cash.redwood.schema.Widget
import app.cash.redwood.tooling.schema.parseTestSchema
import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import org.junit.Test

class WidgetComposeUiGenerationTest {
  @Schema(
    [
      Defaulted::class,
    ],
  )
  interface DefaultedSchema

  @Widget(1)
  data class Defaulted(
    @Property(1) val id: Int,
    @Property(2) val flag: Boolean = true,
  )

  @Test fun `property state is initialized with schema defaults`() {
    val schema = parseTestSchema(DefaultedSchema::class).schema

    val fileSpec = generateComposeUiBinding(schema, schema.widgets.single())
    assertThat(fileSpec.toString()).contains("private var flag: Boolean by mutableStateOf(true)")
    // A property initialized from its default is used as-is; only an uninitialized one is force-cast.
    assertThat(fileSpec.toString()).doesNotContain("as Boolean")
  }
}
