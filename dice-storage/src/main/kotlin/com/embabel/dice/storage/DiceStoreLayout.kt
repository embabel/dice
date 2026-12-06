/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.dice.storage

import com.embabel.dice.storage.model.DerivedFrom
import com.embabel.dice.storage.model.Mention
import com.embabel.dice.storage.model.ProcessedChunkNode
import com.embabel.dice.storage.model.PropositionNode
import com.embabel.dice.storage.model.SourceNode
import org.drivine.migration.Declaration
import org.drivine.migration.StoreLayoutMigration

/**
 * Declarations for migrating a DICE SQL graph from Drivine store layout 1 to layout 2.
 *
 * Layout 1 (drivine4j before 0.8.0, including the 0.6.2 DICE used) held each value as JSON text.
 * Layout 2 keeps temporals and floats typed. A graph that still holds layout 1 is refused on first
 * connect until [StoreLayoutMigration] rewrites it. Neo4j has no store layout and needs none of
 * this.
 *
 * Collector trace and record times are written as ISO text on purpose and stay text; they are not
 * declared here. See `docs/design/durable-storage.md` and
 * https://drivine.org/jvm/migrating-a-graph-from-store-layout-1-to-layout-2/.
 */
object DiceStoreLayout {

    /** Every DICE fragment that holds a temporal or float layout 1 cannot tell from its text alone. */
    fun declarations(): List<Declaration> =
        StoreLayoutMigration.declarationsOf(PropositionNode::class.java) +
            StoreLayoutMigration.declarationsOf(ProcessedChunkNode::class.java) +
            StoreLayoutMigration.declarationsOf(Mention::class.java) +
            StoreLayoutMigration.declarationsOf(SourceNode::class.java) +
            StoreLayoutMigration.declarationsOf("DERIVED_FROM", DerivedFrom::class.java)
}
