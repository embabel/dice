# Consolidation and the dream loop: passes, composition, and the cycle

Admission and reclamation keep bad data out and reclaim what's no longer useful, but they don't make
good data *better*. That's consolidation's job: fold a session's raw facts into long-term memory,
abstract clusters of related facts into higher-level ones, resolve lingering contradictions, and
retire what has decayed. The [knowledge-hygiene](knowledge-hygiene.md) note explains *why*
consolidation is a separate intervention; this note is about *how* it's built — the pass abstraction,
the four passes that ship, and how the dream loop composes them into one repeatable cycle.

```mermaid
flowchart LR
    SNAP["ACTIVE snapshot<br/>(fetched once)"] --> ORCH
    subgraph ORCH ["Dream-loop cycle · one write at the end"]
        direction TB
        P1[SessionConsolidationPass] --> P2[AbstractionPass]
        P2 --> P3[ContradictionResolutionPass]
        P3 --> P4[DecaySweepPass]
    end
    ORCH --> AGG["aggregate every pass's<br/>propositionsToSave"]
    AGG --> STORE[(Proposition store)]
    ORCH --> REPORT["DreamLoopReport<br/>(counts per cycle)"]
```

## Pass SPI and result types

```mermaid
classDiagram
    class ConsolidationPass {
        <<interface>>
        +run(contextId, snapshot) ConsolidationPassResult
    }
    class ConsolidationPassResult {
        <<sealed>>
        Changed
        NoOp
        Failed
    }
    class Changed {
        +propositionsToSave List
        +propositionsToDelete List
        +skipped Int
        +externallyApplied Int
    }
    class DreamLoopOrchestrator {
        <<interface>>
        +consolidate(contextId) DreamLoopReport
        +consolidateNow(contextId) DreamLoopReport
    }
    class DefaultDreamLoopOrchestrator {
        +changeVolumeThreshold Int
        +allowHardDelete Boolean
        +lastActiveCount Map
    }
    ConsolidationPass --> ConsolidationPassResult : returns
    ConsolidationPassResult <|-- Changed
    ConsolidationPassResult <|-- NoOp
    ConsolidationPassResult <|-- Failed
    DreamLoopOrchestrator <|.. DefaultDreamLoopOrchestrator
    DefaultDreamLoopOrchestrator --> ConsolidationPass : runs in order
```

## The pass abstraction

Every consolidation step is a `ConsolidationPass`: it takes the context's snapshot of propositions,
decides what should change, and returns a `ConsolidationPassResult` — **it never writes anything
itself**. That purity contract is the whole design. The orchestrator fetches the snapshot once, runs
each pass over it, and applies the accumulated changes in a single write per cycle, so passes stay
small, independently testable, and reorderable.

```kotlin
interface ConsolidationPass {
    val name: String
    fun run(contextId: ContextId, propositions: List<Proposition>): ConsolidationPassResult
}
```

A result is one of three things, sealed so the orchestrator handles every case:

```kotlin
sealed class ConsolidationPassResult {
    abstract val passName: String

    data class Changed @JvmOverloads constructor(
        override val passName: String,
        val propositionsToSave: List<Proposition> = emptyList(),
        val propositionsToDelete: List<String> = emptyList(),
        val skipped: Int = 0,
        val externallyApplied: Int = 0,
        val summary: String = "",
    ) : ConsolidationPassResult()

    data class NoOp(
        override val passName: String,
        val reason: String = "",
    ) : ConsolidationPassResult()

    data class Failed(
        override val passName: String,
        val cause: Throwable,
    ) : ConsolidationPassResult()
}
```

- **`Changed`** — propositions to upsert (`propositionsToSave`), ids to hard-delete
  (`propositionsToDelete`, honored only when the orchestrator opts in), a `skipped` count, and an
  `externallyApplied` count for transitions a pass already wrote through its own machinery.
- **`NoOp`** — nothing to do; the snapshot is already settled for this pass. Returning `NoOp` rather
  than an empty `Changed` is how the loop detects convergence.
- **`Failed`** — the pass threw; the orchestrator records it and continues with the remaining passes
  rather than aborting the cycle.

Passes must be **idempotent**: running one twice over an unchanged snapshot must yield `NoOp`. Each
pass runs exactly once per scheduled cycle, not in a repeat-until-settled loop within a cycle — a pass
that always reports `Changed` just re-saves its propositions every cycle rather than looping forever.
Convergence happens across successive scheduled cycles, not within a single one.

## The four passes that ship

**`SessionConsolidationPass`** folds a session's propositions into long-term memory by delegating to a
`MemoryConsolidator` — promoting, reinforcing, or merging against the existing ACTIVE set. The session
is supplied at construction; the snapshot it runs against is the long-term set, not the session.

`DefaultMemoryConsolidator` decides that two propositions say the same thing by the cosine similarity
of their texts' vectors when it is given an `EmbeddingService`: a paraphrase that shares few words
matches, and two claims that share most of their words but mean different things do not. Word and
entity overlap decides only for a pair where a proposition has no vector (no embedding service, a
blank text, a failed embedding call, or an empty or all-zero vector). Each distinct text is embedded once per
consolidation, the long-term set included, in batches through a `ConsecutiveFailureBreaker`. Each
measure has its own threshold (`embeddingSimilarityThreshold`, default 0.95; `similarityThreshold` for
word overlap), and a match above 0.9 by either measure reinforces rather than merges. The default is
the cosine at which the reviser auto-merges and the entity resolver auto-accepts: sameness, not
topic. Common embedding models score two different claims on one topic ("Alice will send the
contract", "Alice sent the contract") at 0.7 to 0.9, and a merge keeps one text, so a lower threshold
loses a claim. Cosine scores differ between embedding models, so the embedding threshold is a
setting to tune for the model in use.

**`AbstractionPass`** groups level-0 ACTIVE propositions by resolved entity, hands each group above a
size threshold to a `PropositionAbstractor`, and marks the consumed sources `SUPERSEDED` — this is
what drives **supersession** in the lifecycle. Two guards keep it from inflating forever: an
*idempotency guard* skips a group already covered by a higher-level proposition
(`sourceIds.containsAll(memberIds)`), and a `maxLevel` cap drops any abstraction above the ceiling.

**`ContradictionResolutionPass`** asks a `PropositionReviser` to classify each ACTIVE proposition
against its entity-overlapping peers; for each pair the reviser calls `CONTRADICTORY`, the lower
effective confidence loses and is transitioned to `CONTRADICTED` — this drives **contradiction**. It
prunes candidates to entity-overlapping peers (bounding the classify fan-out) and resolves each
unordered pair once, so a symmetric reviser can't retire both members and leave no survivor.

**`DecaySweepPass`** delegates to the mark-and-sweep collector (see
[reclamation-and-collector](reclamation-and-collector.md)) to move decayed propositions toward
`STALE`. It is **report-only**: the collector writes the transitions itself, so the pass returns empty
save/delete lists and reports the count via `externallyApplied`, avoiding a double write.

## How a cycle composes them

An orchestrator is assembled with `DefaultDreamLoopOrchestrator.withRepository(...)`'s builder,
registering passes in the order they should run:

```kotlin
val orchestrator = DefaultDreamLoopOrchestrator.withRepository(repository)
    .withPass(sessionConsolidationPass)
    .withPass(abstractionPass)
    .withPass(contradictionResolutionPass)
    .withPass(decaySweepPass)

// Scheduled / threshold-gated: may return null if little has changed.
val maybeReport = orchestrator.consolidate(contextId)

// Always runs.
val report = orchestrator.consolidateNow(contextId)
```

`DecaySweepPass` is the report-only pass mentioned above: it drives its own `CollectorRunner` and
writes the `STALE` transitions itself, then reports the count back as `externallyApplied` instead of
via `propositionsToSave`, so `DreamLoopReport.totalTransitioned` still reflects the work without the
orchestrator writing the same transition a second time:

```kotlin
ConsolidationPassResult.Changed(
    passName = name,
    propositionsToSave = emptyList(),
    propositionsToDelete = emptyList(),
    skipped = result.skipped.size,
    externallyApplied = result.applied.size + result.hardDeleted.size,
    summary = "decay sweep: ${result.applied.size} -> STALE, ${result.hardDeleted.size} hard-deleted",
)
```

(from `DecaySweepPass.run`, `dice/src/main/kotlin/com/embabel/dice/operations/consolidation/DecaySweepPass.kt`)

`consolidateNow` is the cycle. It does six things in order, and the shape is deliberate:

```mermaid
sequenceDiagram
    autonumber
    participant Orch as DreamLoopOrchestrator
    participant Store
    participant Pass as Each ConsolidationPass
    Orch->>Store: fetch the ACTIVE snapshot once
    loop passes in registration order
        Orch->>Pass: run(contextId, snapshot)
        Pass-->>Orch: Changed / NoOp / Failed (a Failed pass is logged, not fatal)
    end
    Orch->>Orch: aggregate every Changed pass's propositionsToSave
    Orch->>Store: one saveAll for the whole cycle
    opt allowHardDelete
        Orch->>Store: delete aggregated delete-ids
    end
    Orch->>Orch: record post-cycle ACTIVE count, then build DreamLoopReport
```

Aggregating into a single write is the reason passes don't write themselves: one cycle, one
`saveAll`, regardless of how many passes contributed. Hard deletes are off by default — a pass can
always *express* a delete intent without risking data loss, and only an orchestrator built with
`allowHardDelete` acts on it.

The `DreamLoopReport` rolls up what happened: `totalExamined` (snapshot size), `totalNewPropositions`
(propositions whose id wasn't in the snapshot — genuinely new, like a fresh abstraction), and
`totalTransitioned` (re-saved snapshot members plus deletes plus each pass's `externallyApplied`).

## Triggering: threshold-gated vs. unconditional

There are two ways in. `consolidateNow` always runs a cycle. `consolidate` is the cheap,
run-it-often entry point: it only does the expensive work when enough has accumulated since the last
cycle.

```mermaid
flowchart TB
    C["consolidate(contextId)"] --> D{"active-count delta<br/>≥ changeVolumeThreshold?"}
    D -->|no| SKIP["record the count, return null<br/>(cheap when nothing changed)"]
    D -->|yes| RUN["consolidateNow(contextId)"]
    RUN --> REPORT[DreamLoopReport]
```

The trigger tracks the ACTIVE count per context (`lastActiveCount`) and fires when the delta reaches
`changeVolumeThreshold`. Both entry points hold a **per-context lock** for the whole gate-plus-cycle,
so two triggers for the same context can't both pass the gate on the same stale count and run
overlapping cycles. Different contexts lock independently and still run in parallel; the lock lives on
the orchestrator instance, so a single shared instance is the unit of serialization.

## Where this sits relative to revision

Contradiction shows up in two places, and they're not the same moment. At **ingest**, the
`PropositionReviser` (see [proposition-lifecycle](proposition-lifecycle.md)) classifies a *newly
arriving* proposition against what's stored and demotes the loser immediately. The
`ContradictionResolutionPass` runs later, during a quiet consolidation cycle, sweeping for
contradictions *among already-stored* propositions that no single ingest caught. Same lifecycle
transition (`CONTRADICTED`), different trigger — one reactive, one background. Likewise, abstraction
is where most **supersession** happens, long after the source facts were ingested.

## Configurable behavior

The pass list, the consolidator and abstractor and reviser each pass delegates to, the
`changeVolumeThreshold`, and whether hard deletes are allowed are all configurable through the
orchestrator's copy-builders. What ships is conservative — soft transitions over deletes, consolidate
only past a threshold — so the safe behavior is the default and a deployment opts into anything more
aggressive.
