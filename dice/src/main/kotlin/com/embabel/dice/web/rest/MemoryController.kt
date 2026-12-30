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
package com.embabel.dice.web.rest

import com.embabel.agent.core.ContextId
import com.embabel.agent.rag.service.RetrievableIdentifier
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.StandingVocabulary
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

/**
 * REST controller for DICE memory operations.
 * Provides endpoints for managing stored propositions (CRUD, search, retrieval).
 *
 * @param propositionRepository the store
 * @param standings the standing words a created proposition may stand in; mail's unless given (with
 *   Spring, the application's [StandingVocabulary] bean when there is one). A word outside them is refused.
 */
@RestController
@RequestMapping("/api/v1/contexts/{contextId}/memory")
class MemoryController @Autowired constructor(
    private val propositionRepository: PropositionRepository,
    private val standings: StandingVocabulary = StandingVocabulary.DEFAULT,
) {

    /** The constructor as it was before [standings], kept so code compiled against it still links: mail's words. */
    constructor(propositionRepository: PropositionRepository) : this(propositionRepository, StandingVocabulary.DEFAULT)

    private val logger = LoggerFactory.getLogger(MemoryController::class.java)

    /**
     * Retrieve all propositions for a context.
     */
    @GetMapping
    fun getMemory(
        @PathVariable contextId: String,
        @RequestParam(required = false) status: PropositionStatus?,
        @RequestParam(required = false, defaultValue = "0.0") minConfidence: Double,
        @RequestParam(required = false, defaultValue = "100") limit: Int,
    ): ResponseEntity<MemoryResponse> {
        logger.debug("Retrieving memory for context: {}", contextId)

        var propositions = propositionRepository.findByContextId(ContextId(contextId))

        if (status != null) {
            propositions = propositions.filter { it.status == status }
        }
        if (minConfidence > 0.0) {
            propositions = propositions.filter { it.confidence >= minConfidence }
        }
        propositions = propositions.take(limit)

        val response = MemoryResponse(
            contextId = contextId,
            count = propositions.size,
            propositions = propositions.map { PropositionDto.from(it) },
        )

        return ResponseEntity.ok(response)
    }

    /**
     * Search memory by similarity.
     */
    @PostMapping("/search")
    fun searchMemory(
        @PathVariable contextId: String,
        @RequestBody request: MemorySearchRequest,
    ): ResponseEntity<MemorySearchResponse> {
        logger.debug("Searching memory for context: {} query: {}", contextId, request.query)

        val searchRequest = TextSimilaritySearchRequest(
            query = request.query,
            topK = request.topK,
            similarityThreshold = request.similarityThreshold,
        )

        val results = propositionRepository.findSimilarWithScores(searchRequest)
            .filter { result ->
                result.match.contextIdValue == contextId
            }
            .filter { result ->
                val statusFilter = request.filters.status
                statusFilter == null || result.match.status in statusFilter
            }
            .filter { result ->
                val minConf = request.filters.minConfidence
                minConf == null || result.match.confidence >= minConf
            }
            .filter { result ->
                val types = request.filters.mentionTypes
                types == null || result.match.mentions.any { it.type in types }
            }

        val response = MemorySearchResponse(
            contextId = contextId,
            query = request.query,
            results = results.map { result ->
                SimilarityResultDto(
                    proposition = PropositionDto.from(result.match),
                    score = result.score,
                )
            },
        )

        return ResponseEntity.ok(response)
    }

    /**
     * Get propositions mentioning a specific entity.
     */
    @GetMapping("/entity/{entityType}/{entityId}")
    fun getMemoryByEntity(
        @PathVariable contextId: String,
        @PathVariable entityType: String,
        @PathVariable entityId: String,
    ): ResponseEntity<EntityMemoryResponse> {
        logger.debug("Retrieving memory by entity: {}:{} for context: {}", entityType, entityId, contextId)

        val identifier = RetrievableIdentifier(entityId, entityType)
        val propositions = propositionRepository.findByEntity(identifier)
            .filter { it.contextIdValue == contextId }

        val response = EntityMemoryResponse(
            entity = EntityReference(
                id = entityId,
                type = entityType,
                name = null,
            ),
            propositions = propositions.map { PropositionDto.from(it) },
        )

        return ResponseEntity.ok(response)
    }

    /**
     * Create a proposition directly (without extraction).
     */
    @PostMapping
    fun createProposition(
        @PathVariable contextId: String,
        @RequestBody request: CreatePropositionRequest,
    ): ResponseEntity<PropositionDto> {
        logger.info("Creating proposition for context: {}", contextId)

        val standing = request.standing?.let { word ->
            standings.of(word) ?: return ResponseEntity.badRequest().build<PropositionDto>().also {
                logger.info("Refused a proposition for context {}: '{}' is not a standing of {}", contextId, word, standings)
            }
        }
        val proposition = Proposition(
            contextId = ContextId(contextId),
            text = request.text,
            mentions = request.mentions.map { it.toEntityMention() },
            confidence = request.confidence.coerceIn(0.0, 1.0),
            decay = request.decay.coerceIn(0.0, 1.0),
            reasoning = request.reasoning,
            standing = standing,
        )

        val saved = propositionRepository.save(proposition)

        return ResponseEntity.status(HttpStatus.CREATED).body(
            PropositionDto.from(saved, "CREATED")
        )
    }

    /**
     * Get a specific proposition by ID.
     */
    @GetMapping("/{propositionId}")
    fun getProposition(
        @PathVariable contextId: String,
        @PathVariable propositionId: String,
    ): ResponseEntity<PropositionDto> {
        val proposition = propositionRepository.findById(propositionId)
            ?: return ResponseEntity.notFound().build()

        if (proposition.contextIdValue != contextId) {
            return ResponseEntity.notFound().build()
        }

        return ResponseEntity.ok(PropositionDto.from(proposition))
    }

    /**
     * Delete (retract) a proposition.
     */
    @DeleteMapping("/{propositionId}")
    fun deleteProposition(
        @PathVariable contextId: String,
        @PathVariable propositionId: String,
    ): ResponseEntity<DeleteResponse> {
        val existing = propositionRepository.findById(propositionId)
            ?: return ResponseEntity.notFound().build()

        if (existing.contextIdValue != contextId) {
            return ResponseEntity.notFound().build()
        }

        val deleted = propositionRepository.delete(propositionId)

        return if (deleted) {
            ResponseEntity.ok(DeleteResponse(
                id = propositionId,
                status = PropositionStatus.CONTRADICTED,
                previousStatus = existing.status,
            ))
        } else {
            ResponseEntity.notFound().build()
        }
    }
}
