# Changelog

Notable changes to DICE. Each entry states its compatibility impact on consumers
(anything tracking `0.2.0-SNAPSHOT`): **additive** (safe to
pick up), **behavioral** (same API, different runtime behavior — read the note),
or **breaking** (consumer change required; the entry links the migration notes
and the consumer PRs that deliver it).

## Unreleased

### Changed

- Abstraction keeps standings. `AbstractionPass` leaves out a proposition that is a side of an open
  standing chain (`ACTIVE` and saying a standing, with the same words in another `ACTIVE` standing,
  or linked by `temporal.contradicts` to an `ACTIVE` proposition where a standing is said) until the
  chain is settled; the proposition left holding is abstracted as before, and one that says no
  standing is never held back. The pass judges a chain over the propositions it is given (the dream
  loop gives the whole context); `DefaultMemoryMaintenanceOrchestrator.maintain`, which runs it one
  entity's group at a time, judges over the whole context, so a side whose other side mentions
  another entity waits too. `LlmPropositionAbstractor` shows a `Standing:` line (word and stage)
  for each source that says one, with one guideline line, and the prompt with no standings is
  unchanged; an abstraction says a standing only when all the sources it cites say the same one, else
  none. Before, both sides of an open chain were abstracted together and every abstraction said no
  standing. **Compatibility: behavioral.** A group whose members are in open chains may now fall
  below `abstractionThreshold` and wait.

- A proposition that says no standing now supports the stated claim with its words when that is the
  only live standing for them. One rule, in the reviser (`revise` and `reviseAll`), both duplicate
  sweeps (`DuplicateCollectorStrategy`, `MultiSignalCollectorStrategy`) and `DefaultMemoryConsolidator`:
  an unsaid proposition reinforces or merges into the one `ACTIVE` standing for its words, or into the
  proposition left holding once a chain collapsed; while a chain is open (two or more `ACTIVE`
  standings for the same words, a batch's own included, or a standing change left open in
  other words, two stated propositions linked by `temporal.contradicts`) it joins no side and is kept as its own, or folds
  only with others that say none. The sweeps judge a chain open over the whole context's `ACTIVE`
  propositions, not only their candidates. Before, the reviser folded it into whichever stated match came
  first, even one side of an open chain, `reviseAll` dropped it as a duplicate of the batch's stated
  one, and the sweep and consolidation kept it apart from every stated one. In the sweep it joins one
  standing at most and a stated member survives the fold; a consolidation merge keeps the stated
  standing. Stated against stated is unchanged. **Compatibility: behavioral.** Nothing to change; a
  sweep or consolidation now folds unsaid propositions it used to keep beside a lone standing.

- Session consolidation treats propositions with different standings as different claims.
  `DefaultMemoryConsolidator` (behind `SessionConsolidationPass` and
  `DefaultMemoryMaintenanceOrchestrator`) matched a session proposition against stored ones by text
  and entity similarity alone, so a session "Jonas agrees to Malerbetrieb Nord" was reinforced into, or
  merged with, a stored "Jonas proposes Malerbetrieb Nord", and the agreement was lost. Now only a
  stored proposition with the same `PropositionStanding.keyOf(standing)` is reinforced or merged. A
  session proposition that says a standing and the same words as an `ACTIVE` stored one in another
  standing goes through the reviser's standing-change mechanism, now shared: stored as its own
  proposition, linked, with the side that holds decided by a `StandingChangeResolver`, new constructor
  parameter `standingResolver` (default `StandingChangeResolver.DEFAULT`, left open), pins respected,
  and further standings of those words in the same session linked to the one left holding. Session
  propositions are now taken in the order they were said (`observedAt`, else `validFrom`, else the
  content revision; ties in list order), so `promoted`, `discarded` and `merged` follow that
  order. The propositions to save are in the new `ConsolidationResult.standingChanges`, counted in
  `storedCount` and saved by both callers. Similar words in another standing are kept as their own
  proposition, promoted or discarded as before (for no standing said, see the entry above). Same standing, or none on both sides, is unchanged. **Compatibility: behavioral, additive; binary for Kotlin `copy`.** Java
  constructors of `DefaultMemoryConsolidator` and `ConsolidationResult` are kept; a custom caller of
  `consolidate` that saves the result itself should also save `standingChanges`. Kotlin code compiled
  against `ConsolidationResult.copy` must be recompiled (the source is unchanged).

- The duplicate sweep treats propositions with different standings as different claims.
  `DuplicateCollectorStrategy` and `MultiSignalCollectorStrategy` used to fold the same words
  proposed and agreed into one when a `StandingChangeResolver` (`DEFAULT` among them) left the change
  open with both `ACTIVE`, retiring one side and moving its evidence onto the other. Now two
  propositions whose standings differ are never folded while both are `ACTIVE` (for no standing
  said, see the first entry). Same standing, or none on both sides, folds as before.
  Once a chain has collapsed them, one `SUPERSEDED`, the superseded one is no sweep candidate, so it
  keeps its standing and link, and the holder may still fold with others of its own standing. Each
  strategy records an edge between standings as vetoed, by a zero-weight `standing` signal built in
  whatever scorers are configured, and `MultiSignalCollectorStrategy`'s component guard takes an
  unscored pair of them as a contradiction. New `PropositionStanding.keyOf(standing)` and
  `PropositionStanding.UNSAID_KEY` say which propositions are the same claim, for the sweep and the
  graph store's `standingKey` alike. **Compatibility: behavioral.** A sweep keeps propositions it
  used to fold; nothing to change.

- The graph store's exact-text dedup is keyed on `(contextId, text, standing)`, up from
  `(contextId, text)`, so the same words said in another standing ("Ana asked for Tuesday", then the
  same words agreed) are saved as a proposition of their own. Before, such a save folded back into
  the stored proposition, and under `StandingChangeResolver.NEWEST` the original was then saved
  `SUPERSEDED` with nothing for the claim left `ACTIVE`. The same words in the same standing, or
  twice with no standing, still fold into one. The database constraint is now
  `Proposition(contextId, text, standingKey)` (`DrivinePropositionRepository.exactTextConstraintSpec()`),
  where `standingKey` is a new node property holding the standing's name, or `-` when there is none:
  no standing has to be a value of its own, and a constraint on the nullable `standing` cannot say
  that (Neo4j leaves a node without the property out of the constraint, SQLite's unique index takes
  two nulls as distinct). The in-memory and JSON stores, which never dedup on text, are unchanged.
  **Compatibility: behavioral.** Upgrade: none needed with `dice-storage-autoconfigure`. Provisioning
  declares the new constraint, and a startup runner (`drivine.schema.enabled`, on unless set false)
  drops the old `(contextId, text)` one, which Drivine would otherwise leave in place, refusing the
  new saves. No data changes: the propositions the old constraint allowed, the new one allows too.
  A node written before `standingKey` existed is outside the constraint until it is next saved, and
  the dedup lookup still finds it by its `standing`, seeking a `(contextId, text)` range index
  (`exactTextIndexSpec()`), which the runner makes in the old constraint's place. A host that declares
  its own schema declares `exactTextConstraintSpec()` and `exactTextIndexSpec()` in place of
  `(contextId, text)` and calls
  `DrivinePropositionRepository.retireTextOnlyConstraint(persistenceManager)` once at startup.
  World progression on SQLite drops both constraints. `PropositionNode` gains `standingKey`, so Kotlin
  code calling its constructor or `copy` recompiles. `AbstractPropositionStoreContractTest` saves a
  standing change in the same words and checks each link is its own proposition.

- Drivine `query`, `count`, `findPinned`, and filtered vector search now honour
  `PropositionQuery.pinned`. Those reads used to ignore the flag and return pinned
  and unpinned propositions together. A node with no `pinned` property counts as
  unpinned, matching scoped reads. **Compatibility: behavioral.**

- A re-embed gets past a block of propositions the embedder always rejects. Once
  `ConsecutiveFailureBreaker` has tripped, it lets one call through after skipping 1, 2, 4, 8…
  calls, and a call that succeeds resets it. Before, a tripped breaker made no more calls, and
  propositions load in a stable order, so every rerun stopped at the same place and nothing after it
  was re-embedded. The new `attemptEach` runs a list through the breaker, then goes back over what
  it skipped, probing as it goes, until a pass makes no call. `reembedAll` on the in-memory, JSON
  and Drivine stores remembers the first id a run skipped and starts the next call there, wrapping
  around so the earlier failures are retried too. The position is a field on the repository and is
  not kept across a restart; a run that attempts every proposition leaves it where it was. The
  default `reembedAll` has no state and always starts at the front. Failures are named in the order
  they were attempted. The JSON store's embed on load uses the breaker too. Java code calls
  `attemptEachCall`, which takes an `ItemCall` that may throw checked exceptions and returns one
  `Outcome` per item. A dead embedding service now costs about log2(n) more calls over n
  propositions, 10 instead of 5 over 20. **Compatibility: behavioral.** Upgrade: code that calls
  `attempt` or `attemptCall` after the breaker trips sees an occasional call run where it was
  always skipped before.

- Drivine is now 0.10.0, up from 0.6.2. On SQLite, Drivine 0.8.0 moved to store layout 2, which
  keeps values typed rather than as text (liberation-data/drivine4j#822). Scoped reads ordered by
  `CREATED_DESC`, and `ChunkHistoryStore.getLastBookmark`, now order by the stored instant itself on
  every store, where SQLite used to sort a key built from its text. Drivine 0.10.0 keeps nanoseconds
  on a saved instant and in Cypher parameters (liberation-data/drivine4j#919, #920), so a
  proposition whose timestamp ends in `.123456001Z` still round-trips and no longer aborts the decay
  sweep on SQLite. An existing SQLite, Postgres or Oracle database written in layout 1 must be
  migrated before this version will open it; see `docs/design/durable-storage.md` and
  [Drivine's layout guide](https://drivine.org/jvm/migrating-a-graph-from-store-layout-1-to-layout-2/).
  **Compatibility: behavioral.**

- `DrivinePropositionRepository.findClusters` measures every pair of the candidates exactly, on
  Neo4j as on SQLite, through Drivine's `loadNearestAmong` with `AmongNeighbours.AFTER`. Before, on
  Neo4j it asked the vector index for each candidate's `topK + 1` nearest propositions across every
  context and only then kept the candidates. When `query` was scoped to a context and closer
  propositions sat in another one, they used up `topK` and the scoped pair was never returned. The
  cost and memory now grow with the square of the number of candidates on every store, so keep
  `query` narrow on a large store. The `vectorIndexName` constructor parameter is removed, since
  nothing reads the index by name any more. **Compatibility: breaking** for a caller that passes
  `vectorIndexName`; behavioral otherwise.

- A `VectorSearchRequest` must name a context. `forText` and the Kotlin block throw
  `IllegalArgumentException` when the filter has none. Before, such a request was accepted and a
  store that implements `FilteredVectorSearch` could search every context with it. To search
  several contexts, use `ScopedVectorSearch` with a `ContextReadScope` and a
  `ReadVectorSearchRequest`. `toString` on `VectorSearchRequest`, `ReadVectorSearchRequest` and
  `ReadKeywordQuery` shows the length of the query text or the number of tokens in place of the
  text or the tokens. **Compatibility: behavioral.**

- Entity names are compared through a `NameNormalizer`, and the standard one applies its person
  rules only to entities labelled `Person`. Before, every name lost a leading English title, a
  trailing generational suffix and a single-letter middle initial, and "Last, First" was turned
  around, whatever kind of entity it named. "Series A Round" and "Series B Round" both compared as
  "Series Round" and could resolve to one entity, and "Paris, France" compared as "France Paris".
  Now a name that is not a person's only has its whitespace collapsed. Each name is normalized
  with the labels of its own entity: a mention's type for a mention, the stored labels for a known
  or stored entity. For a person's name the rules now recognize letters and whitespace in any
  script, so "José M García" compares as "José García" and a non-breaking space separates name
  parts like any other space. This applies to `NormalizedNameCandidateSearcher`,
  `PartialNameCandidateSearcher`, `KnownEntityResolver`, `InMemoryEntityResolver` and
  `GroundedMentionFilter`. `NormalizedNameCandidateSearcher.normalizeName` and
  `DefaultCanonicalNameSelector` still apply the person rules to every name. Migration:
  `PersonNameNormalizer.english().forEveryName()` compares every name as a person's again. Pass it
  to `PropositionPipeline.withNameNormalizer`, to
  `IncrementalPropositionExtraction.withNameNormalizer` and to
  `DefaultCandidateSearchers.create(repository, normalizer)`. A schema whose people carry another label names it with
  `PersonNameNormalizer.english().withPersonLabels("Contact")`. A name with nothing left after normalization matches nothing. Stored entities are not changed.
  **Compatibility: behavioral.**

- A candidate searcher whose store call fails now logs a warning that names the search and the
  exception class. The name or id searched for and the stack trace are logged at debug level. `DefaultGroundingResolver` does the same for a failed lookup. Before, these were logged at
  debug level only, so a store outage showed up as mentions resolving to new entities with nothing
  in the log. The searcher still returns no candidates and resolution carries on.
  **Compatibility: behavioral.**

- A mention the mention filter leaves unresolved now stays unresolved. Before, entity resolution
  assigned ids by span and type, so such a mention got the id of an accepted mention with the same
  span and type elsewhere in the chunk. `PropositionExtractor.resolvePropositions` is now
  documented to return the propositions and their mentions in the order it was given them, and the
  pipeline applies the filter's verdicts by position. When an extractor's output does not line up
  with what it was given, by count or by each mention's span and type, and the chunk had a mention
  dropped or left unresolved, the pipeline clears every id in the propositions that do not line up
  and logs one warning saying how many it cleared. Migration: `withMentionFilter(filter,
  RejectedMentionHandling.KEEP)` keeps the earlier resolution of rejected mentions, and an extractor
  whose `resolvePropositions` keeps the order and the mentions it was given, as
  `LlmPropositionExtractor` does, is not affected by the clearing. **Compatibility: behavioral.**

- `PropositionPipeline` applies the mention filter itself, for every `PropositionExtractor`, and
  passes `null` as the `mentionFilter` argument of `toSuggestedEntities`. An extractor that ignores
  that argument has its mentions filtered all the same. `LlmPropositionExtractor.toSuggestedEntities`
  called directly with a filter asks it through `validateMentions`, which gives the same result for
  a filter that only implements `isValid`. For rejected mentions the pipeline logs one line of
  counts per chunk, at warning level when a mention was dropped or left unresolved and at debug
  level otherwise. Spans are logged at debug level only, by the pipeline and by
  `LlmPropositionExtractor`. **Compatibility: behavioral.**

- The build now checks the committed public API listings of the published modules. Right after compile, the
  build fails when a module's compiled public API differs from its `api/*.api` file. To update the listings
  after an API change, run `./mvnw -B -Dapi.listing.mode=update process-classes`. Drivine's generated query
  DSL in `dice-storage` is not listed. **Compatibility: additive.** A build change only; consumers see no
  difference.

- `Neo4jRagPropositionRepository` is now `RagAdapterPropositionRepository`, in the same package.
  The store never used Neo4j itself: it joins any `PropositionStore` to embabel-agent's
  `NamedEntityDataRepository`. The old name stays as a deprecated class that extends the new
  one, with the same constructor, so Kotlin code, Java code and code already compiled against
  the old name keep working. `RagAdapterPropositionRepository` is `open` for that reason only.
  It is marked `@ApiStatus.NonExtendable`, and a host should not subclass it. A store logs under
  the name it was built with, so log settings for the old name still apply to stores built
  through it. **Compatibility: additive.** New code uses `RagAdapterPropositionRepository`.

- The `dice` module no longer depends on `org.javers:javers-core`. DICE never called it.
  **Compatibility: behavioral.** Upgrade note: a host that used javers, or the gson, classgraph
  and picocontainer jars it brings, only because DICE put them on the classpath must now
  declare `org.javers:javers-core` (or the jar it needs) in its own build.

- The `dice` jar no longer contains `cypher/find_entity_by_text_distance.cypher`. Nothing in DICE
  loaded it, and it was the one query in DICE that called an APOC function. **Compatibility:
  behavioral.** A host that read this resource from the jar keeps its own copy.

- `LlmPropositionReviser` and `DefaultMemoryConsolidator` reinforce a stored proposition through one
  internal helper. A merge of identical propositions, a reinforcement by a similar one and a
  consolidator reinforcement each keep their own confidence step and cap, and the reviser's two
  rules keep their decay factors. The helper folds the new proposition's grounding, provenance
  entries and source ids into the stored one with `Proposition.absorbEvidence`, leaving out the
  stored proposition's own id, adds one to `reinforceCount`, and stamps `contentRevised` and
  `metadataRevised` with one instant. The reviser stamps `lastAccessed` with it too. A configured
  `TrustScorer` writes its score afterwards, which moves `metadataRevised` again. **Compatibility:
  behavioral.** A reinforced proposition carries the new proposition's source ids, and its
  `metadataRevised` moves with `contentRevised`.

- Drivine 0.6.2. Since 0.5.0 the index and constraint spec classes in `org.drivine.schema`
  (`VectorIndexSpec`, `UniquenessConstraintSpec`, `RangeIndexSpec` and the others) ship in
  Drivine's `drivine-cypher-compiler-jvm` artifact, in the same package, so a host must not
  exclude that artifact. No source changes. A statement run outside a transaction is now
  committed, and on Oracle the `@CaseInsensitive` text copy is stored as a CLOB.
  **Compatibility: behavioral.** A host on Drivine 0.5.0 moves to 0.6.2 with it.
  **Compatibility: breaking** for a graph kept in a SQLite file made by an earlier Drivine: 0.6.2
  refuses it with `ReusedIdsException` and has no migration, so back the file up before upgrading.

- embabel-agent 1.5.4 and embabel-build-parent 2.0.4. No source changes. The parent moves the
  managed Jackson 2 line to 2.21.7. **Compatibility: breaking** for a host that calls
  `toolObject()` on DICE's `Memory`, which is an `LlmReference`: 1.5.4 removes that method, so use
  `promptRunner.withReference(memory)` instead. See embabel-agent's release notes for its other
  changes.

- Every module compiles with Kotlin 2.2.21, the version the build parent manages. `dice-storage`
  and `dice-storage-autoconfigure` no longer override it to 2.2.0, and their published poms
  declare `kotlin-stdlib` 2.2.21. **Compatibility: behavioral.** A host whose build does not manage
  the Kotlin version resolves 2.2.21 through them.

- Drivine 0.5.0, in step with embabel-chat-store and embabel-agent-rag-graph. 0.5.0's changes are
  in Drivine's Cypher-to-SQL compilers and its Oracle, Postgres and SQLite backends; its starter,
  Spring and codegen jars are unchanged. It is binary-compatible with dice-storage built on 0.4.1:
  every Drivine method and field that build links to is still there. No source changes. Behaviour
  changes: full-text search on Postgres, SQLite and Oracle without Oracle Text now scores by BM25,
  as Neo4j does, so hit order and what passes a score threshold can change there; and compiled
  writes on Postgres plan their per-row reads as nested loops. **Compatibility: behavioral.** A
  host on Drivine 0.4.1 can move to 0.5.0 with or without this build.

- Drivine 0.4.1, in step with embabel-chat-store and embabel-agent-rag-graph. 0.4.1 is mostly
  work in Drivine's Cypher-to-SQL compilers, plus `@CaseInsensitive` and an `ignoreCase` option on
  its index and constraint specs; its starter and codegen jars are unchanged. It is
  binary-compatible with dice-storage built on 0.4.0: every Drivine method and field that build
  links to is still there. No source changes. Two behaviour changes: `randomUUID()` on Oracle
  needs Oracle 23.9 or later, and a value of a known kind is now refused where an operator or
  function takes another, as Neo4j does. **Compatibility: behavioral.** A host on Drivine 0.4.0
  can move to 0.4.1 with or without this build.

- Drivine 0.4.0, in step with embabel-chat-store and embabel-agent-rag-graph. 0.4.0's changes are
  in Drivine's Cypher-to-SQL compilers and its Oracle, Postgres and SQLite backends; its schema
  specs, annotations, starter and codegen are unchanged. Unlike 0.3.0, it is binary-compatible
  with dice-storage built on 0.3.0: every Drivine method and field that build links to is still
  there. No source changes. **Compatibility: behavioral.** A host on Drivine 0.3.0 can move to
  0.4.0 with or without this build.

- Drivine 0.3.0, in step with embabel-chat-store and embabel-agent-rag-graph. 0.3.0 drops the
  compiled constructor a Kotlin call to `UniquenessConstraintSpec` with a defaulted argument links
  to, so a library built on 0.2.0 can fail with `NoSuchMethodError` on 0.3.0, and a host resolves
  the Drivine its libraries were built on. No source changes. A Neo4j index in the way of a
  uniqueness constraint is now reported as `EnsureResult.BlockedByIndex` rather than thrown, and a
  failed constraint counts as a violation only when the data shows a repeated key.
  **Compatibility: behavioral.** A host on Drivine 0.2.0 moves to 0.3.0 with it.

- Drivine 0.2.0, in step with embabel-chat-store 0.7.0 and embabel-agent-rag-graph 0.6.0. Drivine is
  not binary-compatible across minor versions, so a host resolves the one Drivine its libraries were
  built on. **Compatibility: behavioral.** A host on Drivine 0.1.9 moves to 0.2.0 with it.

- Drivine 0.1.9, in step with embabel-chat-store and embabel-agent-rag-graph. 0.1.9 cascades a
  delete through every level of a recursive view. **Compatibility: behavioral.** A host on Drivine
  0.1.8 moves to 0.1.9 with it.

- Drivine 0.1.8, in step with embabel-chat-store and embabel-agent-rag-graph, so a host that uses
  them together resolves one Drivine. **Compatibility: behavioral.** A host on Drivine 0.1.6 moves
  to 0.1.8 with it.

- Drivine 0.1.6. A 0.1.x release can change the compiled signature of a method, as 0.1.6 did for
  `saveAll`, so a host resolves the Drivine its libraries were built on.
  **Compatibility: behavioral.** A host on Drivine 0.1.5 moves to 0.1.6 with it.

- `dice-storage` moves to Drivine 0.1.5 and its `StatelessGraphObjectManager`. Drivine 0.1.x
  deprecates `GraphObjectManager`, whose saves depend on a session snapshot. The stores and the
  autoconfiguration take the stateless manager, and `PropositionNode` carries a `@NodeStamp`.
  `setProvenance` and the dedup evidence merge save against the stamp they loaded, and load again
  (three attempts) when the save is refused because another writer changed the proposition in
  between. `save(proposition)` is unchecked, as `Proposition` carries no stamp. Cypher of the
  repository that writes a `:Proposition` or one of its relationships marks the stamp.
  **Compatibility: breaking.** A host that uses the graph store:
  - supplies a `StatelessGraphObjectManager` bean (`GraphObjectManagerFactory.stateless(...)`) in
    place of the `GraphObjectManager` one, and resolves Drivine 0.1.5;
  - adds `Stamps.setClause("p")` to Cypher of its own that changes a `:Proposition` node, and
    `Stamps.linksClause("p")` to Cypher that adds, removes or changes one of its relationships.
    Without them a checked save does not notice the write;
  - sees a new property, `__drivine.stamp`, on every saved `:Proposition` node. Cypher that reads
    every property of the node reads this one too.

  **Compatibility: behavioral.** `setProvenance` and a deduplicated `save` can throw Drivine's
  `StaleObjectException` when the proposition is changed by another writer on each of the three
  attempts.

- `Proposition`, `ExtractionRunKey` and `Citation` JSON no longer write `contextIdValue`. Each still
  writes `contextId`, which holds the same string. **Compatibility: behavioral.** Upgrade: a
  consumer that reads `contextIdValue` from this JSON reads `contextId` instead. Stored
  `Proposition` files that still carry `contextIdValue` load as before.

- The extraction strategies and `PropositionPipeline.process` no longer turn an `Error` into a null
  slot or a `Failed` chunk. An `Error` now reaches the caller. Exceptions are handled as before.
  **Compatibility: behavioral.** Upgrade: code that relied on an `Error` coming back as a null slot
  or a `Failed` chunk must catch the `Error` where it calls `execute` or `process`.

- `ConsecutiveFailureBreaker` sets the thread's interrupt flag again when a call is interrupted. The
  interrupt still counts as one failure. **Compatibility: behavioral.** Upgrade: code that checks
  `Thread.interrupted()` after a breaker call now sees the interrupt, and should handle it as it
  would any other interrupt.

- The concurrent extraction strategies carry an interrupt back to the caller. When an extraction is
  interrupted on a pool thread, its slot is null as before, the pool thread's flag is cleared, and the
  flag of the thread that called `execute` is set when `execute` returns or throws. A batched
  strategy holds it until its last window, so a later chunk run on the calling thread is not failed
  by an earlier interrupt, and `PropositionPipeline.process` holds it until its resolution stage is
  done, so it fails only the chunk it came from. **Compatibility:
  behavioral.** Upgrade: code that checks `Thread.interrupted()` after `execute` now sees the
  interrupt and should handle it as it would any other.

- When the executor rejects a chunk, the concurrent strategies wait for the chunks they already
  handed over before they throw the `RejectedExecutionException`. Before, the exception reached the
  caller while those chunks were still running. When the rejection comes from an executor that was
  shut down, a chunk that was handed over but had not started is given up and never runs its
  extraction, so `shutdownNow`, which drops queued tasks, cannot leave the strategy waiting forever.
  **Compatibility: behavioral.**

### Added

- `Proposition.standing`: where what a proposition says stands (`PropositionStanding`: asked,
  proposed, agreed, declined, under review, done, fact), so a proposal is not stored as a decision.
  Nullable; null for every proposition stored before it and for extraction that does not ask.
  `SuggestedProposition`, `PropositionDraft`, the proposition DSL, `Proposition.create` and the REST
  DTOs carry it; `withStanding` changes it and counts as a content change. The small-model extraction
  format fills it (it no longer puts the standing word in `reasoning`). The graph store keeps it as a
  `standing` node property by name; a node without one, or with a name this version does not know,
  reads as null. The JSON file store writes it only when set, so a file without standings is
  written byte for byte as before, and reads a name it does not know as null too. A reinforcement
  never changes a stored standing. The reviser's classifier is shown each proposition's standing on a
  `Standing:` line, with a short note on judging standings, only when some proposition in the call
  says one, so a prompt without standings is unchanged. `AbstractPropositionStoreContractTest` checks that it round-trips.
  **Compatibility: additive.** No migration. `SuggestedProposition.standing` is left out of the
  answer schema, so Dice's default prompt is unchanged. `Proposition`'s previous constructor is
  kept; Kotlin code calling `copy` or the defaulted constructor recompiles.

- Standing words are the application's own (experimental). `PropositionStanding` is now a value, a
  word on one of four fixed `StandingStage`s (`OPEN`, `SETTLED`, `REJECTED`, `WITHDRAWN`), rather
  than a fixed enum, and a `StandingVocabulary` is the words an application uses: medicine's
  suspected and ruled out, law's draft, enacted and repealed. The word is the identity (equality,
  `keyOf`, the graph store's `standingKey`, the duplicate sweep and consolidation compare words);
  the stage is what code that reasons about standings reads. `StandingVocabulary.DEFAULT` is mail's
  seven words, kept as the constants `PropositionStanding.ASKED` to `FACT` with the stored names
  unchanged. The small-model extraction asks for a vocabulary's words (`CompactFormat(max,
  standings)`, `ExtractionAssembly.smallModel(standings = ...)`), listing each with its description
  or stage; with mail's words its prompt is unchanged. `CompactProposition.standing` is now the word
  the model wrote, read with the format's vocabulary: the answer schema is made from the class, so
  it no longer lists the words (with embabel-agent 1.5.5 a schema cannot vary per call), the prompt
  does, and a word outside the vocabulary reads as no standing rather than failing the answer. The
  stores read stored words with a vocabulary: `JsonFilePropositionRepository(path, embeddingService,
  standings)`, `DrivinePropositionRepository(..., standings)`, `PropositionGraphMapper.toProposition(view,
  standings)`, and any JSON reader given one under `StandingVocabulary.JSON_ATTRIBUTE`; a stored word
  not in the vocabulary reads as no standing, as before. `MemoryController(repository, standings)`
  takes `CreatePropositionRequest.standing` as a word (now a `String`) and refuses one outside its
  vocabulary with 400. The classify prompts tell the model each of an application's words' stage;
  with mail's words they are unchanged. `byRules` quotes a word that is no plain Prolog atom. With
  Spring Boot, `embabel.dice.standings.words.<word>=<stage>` (and `descriptions.<word>`) builds the
  `StandingVocabulary` bean, mail's words when none are declared, which the small-model format and the
  graph store take; an application's own bean wins. **Compatibility: additive for stored data;
  source and binary changes within this unreleased experimental API.** Stored names, JSON and the
  graph store's `standing` and `standingKey` values are unchanged for mail's words, and data written
  with the enum reads back unchanged. `PropositionStanding.entries`, `valueOf` and `fromJson` are
  gone (use `StandingVocabulary.DEFAULT.standings` and `StandingVocabulary.of`); Kotlin imports of
  the constants go through `PropositionStanding.Companion`. A standing read from JSON is now read
  leniently everywhere (a draft's too). The previous constructors of the stores, the mapper and the
  controller are kept. `DiceStorageAutoConfiguration.drivinePropositionRepository`, a stable `@Bean`
  method, takes an `ObjectProvider<StandingVocabulary>` too: binary-breaking only for code that calls
  or overrides the bean method itself; Spring's wiring is unchanged.

- Standing changes are chains, resolved by a strategy (experimental). Different standings are
  different claims, linked as a chain only when they are the same claim. A new proposition that is the
  same claim as a stored one (the same words by canonical text, or classified IDENTICAL) with a
  different standing is no longer a merge or reinforcement: `LlmPropositionReviser` stores it as its own
  proposition linked to the stored one and returns a `RevisionResult.Contradicted`, and
  `StandingChangeResolver` decides which link holds: `DEFAULT` (open, both `ACTIVE`, the new one listing
  the old in `temporal.contradicts`, `ConflictType.Contradiction`), `NEWEST` (the newer by observed,
  valid-from or revision time holds; the other becomes `SUPERSEDED` with its standing and confidence
  kept and is listed in `temporal.supersedes`, `ConflictType.WorldProgression`), `of(name, detector)`
  over a `ConflictDetector`, `byClassifier(reviser)` over `PropositionReviser.classify`, and
  `byRules(prologEngine)` over a `supersedes_standing/2` rule base; `unlessOutranked(authorityResolver)`
  keeps a lower authority tier from holding over a higher one. A claim only SIMILAR, or matched on
  embedding score alone (auto-merge), in another standing is a different claim: kept as its own,
  unlinked, and never retires the stored one; auto-merge leaves such a candidate to the classifier.
  (An earlier build of this change also chained SIMILAR matches and auto-merges, and under `NEWEST` a
  small model's loose SIMILAR at 0.7 to 0.8 superseded true claims. What that build stored is left
  as it is: nothing re-checks its links, and an open one keeps unsaid propositions with either side's
  words apart until a side is retired.) The same standing, SIMILAR
  included, reinforces as before. The classify prompts' standings guidance says so: the same claim at
  another stage, its words changed with the stage ("Jonas proposes", then "Jonas chose"), is IDENTICAL;
  a related but different claim is SIMILAR or UNRELATED (before, a later stage was SIMILAR); a prompt
  with no standings is unchanged. `DefaultMemoryConsolidator` asks no classifier, so there only the same
  words make a standing change, by design. `LlmPropositionReviser.reviseAll` now leaves the store as
  `revise` on each proposition in turn, each result saved before the next, does: the same propositions
  `ACTIVE` or `SUPERSEDED`, the same standings, the same links between the same claims and the same
  grounding in each holder (a seeded property test pins it). It takes `revise`'s own decisions against a
  run view that finds the batch's earlier propositions by their words, and a proposition whose fast path
  could depend on one still waiting for the classifier waits for its answer. Two documented exceptions:
  similarity searches do not see the batch's own propositions (not stored yet), so one in other words is
  never linked to one the same batch added; and the same words in a standing already said in the batch
  are dropped as before. Among several live standings of the same words, the new proposition's own is
  taken first, then the one said last, whatever order the store lists them in. A pinned proposition, stored or new, is
  never superseded. What decided is kept on the new proposition under the new
  `DiceMetadataKeys.RESOLVED_BY`; `ContradictionResolutionPass` writes the same key on what it retires.
  `withStandingResolver` sets it; `embabel.dice.revision.standing-changes=open|newest` builds the bean
  with Spring Boot (`StandingResolutionAutoConfiguration`). A batch no longer drops the same words said
  in a second standing as a duplicate: it links them as a chain the same way, and among several matches one with the new proposition's own
  standing is reinforced first. `EvidenceConverter.fromContradiction` reads a new claim stored as
  `SUPERSEDED` (an older statement read late) as the previous one.
  **Compatibility: behavioral, for propositions with standings, and for a batch's order.** Propositions
  without a standing revise as before, but for two things. Where several live stored propositions have
  the same words, the one said last is now matched, not the first the store lists. And in `reviseAll`, a
  proposition after one waiting for the classifier that may change what it matches is decided after it, as `revise` in turn decides,
  so a restatement after a contradiction of the same stored proposition is now its own proposition
  rather than merged into the contradicted one; such a batch may take more classify calls. `LlmPropositionReviser`'s previous constructor is kept; Kotlin code
  calling `copy` recompiles.

- Agreement loop (experimental). `AgreeingPropositionReviser` wraps one or more revisers and accepts a
  classification only when at least `quorum` answers agree, of at most `maxVotes` (defaults 2 of 3),
  asking `voters[i % voters.size]` for vote `i` and stopping once each candidate is decided or can no
  longer be. A voter that throws abstains. Without agreement it gives no classification, which the
  contradiction-resolution pass and `StandingChangeResolver.byClassifier` read as undecided. Each vote
  is recorded (`ClassificationVote`, `AgreementOutcome`, `AgreementListener`), and the accepted
  classification's reasoning lists them. `revise` and `reviseAll` go to the first voter.
  **Compatibility: additive.**

- Extraction assemblies. `LlmPropositionExtractor` is now assembled from strategies, in
  `com.embabel.dice.proposition.extraction.assembly`: how a chunk is split into calls
  (`ExtractionUnitStrategy`: whole chunk, or per turn with the turns before it), the format (prompt,
  answer schema and reader together, `ExtractionFormat`), the output language (`OutputLanguage`),
  post-extraction checks (`PropositionCheck`: `GroundingInSource`, which needs a grounding to be a
  whole run of the source's words, so a quote found only inside a longer word, such as "turn" in
  "return", is dropped in scripts that space their words (Latin, Cyrillic, Greek, Armenian,
  Georgian), while other scripts, such as Chinese, Thai, Korean or Arabic, are matched anywhere; and
  `NumbersInSource`, which compares numbers, decimals and times by value) and model-option
  tuning (`ExtractionLlmTuning`). `ExtractionAssembly.DEFAULT` is how Dice has always extracted;
  `ExtractionAssembly.SMALL_MODEL` is for small local models and requires native structured output
  (`requireSupportedBy` fails clearly when the model's service lacks it). `withAssembly` and
  `withDroppedListener` set them on an extractor. With Spring Boot, `embabel.dice.extraction.assembly`
  picks one and `PropositionExtractionAutoConfiguration` builds each strategy as a replaceable bean.
  A per-turn extraction skips turns marked `Turn.contextOnly` (shown for sense only) and records
  the turn each proposition came from in its metadata (`dice.turn.index`, and `dice.turn.id` when
  the turn has an id), which `toProposition` carries onto the `Proposition`; for this
  `SuggestedProposition` gains `metadata`, never read from the model's answer. When one turn's call
  fails, only that turn's propositions are lost (logged as a warning); a chunk whose every call fails
  throws the first failure.
  The new types are `@ApiStatus.Experimental`. **Compatibility: additive.** The default extractor
  sends the same call and prompt as before. `LlmPropositionExtractor` and `TemplateModel` gain
  constructor parameters with defaults (as does `SuggestedProposition`); their previous constructors are kept, so Java and compiled
  callers still link, but Kotlin code calling `copy` or the defaulted constructor recompiles.

- `LlmCandidateBakeoff.withRetryableFailure`, `VectorCandidateSearcher.withRetryableFailure` and
  `AgenticCandidateSearcher.withRetryableFailure` let an application say which failures mean "try
  again later" rather than "no match" (#275). Before, every failed LLM call in the bakeoff or the
  agentic searcher resolved as "no match", and every failed vector search (such as a failed
  embedding call) found no candidates, so a timed-out or busy model server made entity
  resolution mint a duplicate and the window was recorded as processed. A failure the test picks
  out, or one whose cause it picks out, is now thrown unchanged from `selectBestMatch` or `search`,
  so the pipeline fails the window and nothing is minted or recorded. Other failures keep today's
  behaviour, and with no test configured nothing changes. `DefaultCandidateSearchers` still builds
  the vector searcher without a test; build the list yourself to opt in. All three classes gain a last
  constructor parameter, `retryableFailure`, defaulting to null. `@JvmOverloads` keeps every
  existing explicit constructor, but Kotlin callers that relied on default arguments must recompile,
  and `LlmCandidateBakeoff.copy` takes one more argument.
  **Compatibility: additive; source compatible, recompile Kotlin callers.**

- `NameNormalizer` chooses how entity names are compared, and `PersonNameNormalizer` is the
  built-in implementation with its rules open to change: the labels that mark a person, the titles
  and suffixes removed, and whether middle initials and "Last, First" order are handled. Java
  builds one with a chain, `PersonNameNormalizer.english().withTitles("Herr", "Frau")`, and Kotlin
  with a block, `PersonNameNormalizer { titles("Herr", "Frau") }`. `NameNormalizer.whitespaceOnly()`
  has no language-specific rules, and a lambda `(name, labels) -> ...` is a normalizer.
  `PropositionPipeline.withNameNormalizer` and `EntityPipeline.withNameNormalizer` set it for a
  run. `DefaultCandidateSearchers.create` and `withoutVector` take one as a second argument, and
  the name searchers, `KnownEntityResolver`, `InMemoryEntityResolver`, `GroundedMentionFilter` and
  `IncrementalPropositionExtraction` each have `withNameNormalizer`.
  `NormalizedNameCandidateSearcher` and `PartialNameCandidateSearcher` gain Java constructors for
  their shorter argument lists.
  **Compatibility: additive.**

- Scoped reads, **EXPERIMENTAL** (may change before 1.0). These are interfaces and value types. See
  "Scoped reads" in the user guide.
  - `ContextReadScope` names the contexts a read may touch: at least one, each by id.
  - `ScopedReadSpec` holds the scope a read may touch and the filters it keeps. `narrow` adds a
    filter and `narrowToContexts` keeps some of the contexts. A narrowed spec reports only the
    contexts it allows.
  - `ReadCriteria` says which propositions a read keeps. It has no context field, so only a scoped
    read accepts it. `ReadQuery` adds an order and a limit. `ReadKeywordQuery` is the tokens, the
    criteria and the limit of a keyword match. `ReadVectorSearchRequest` is the text, the criteria,
    the result size and the score floor of a similarity search. Pair it with `ScopedVectorSearch` and
    a `ContextReadScope` to search several contexts.
  - `ReadBudget` caps the rows a read returns or counts and the vector candidates a similarity
    search has.
  - `ScopedReads` (query, count, keyword match) and `ScopedVectorSearch` (similarity search) are the
    interfaces a store implements. It lists `StoreCapability.SCOPED_READS` and
    `StoreCapability.SCOPED_VECTOR_SEARCH`.
  - A store lists the `ReadCriterion` and `ReadOrder` entries it applies. A read that sets any other
    throws `UnsupportedCapabilityException`.
  - `ReadScopeViolationException` is thrown when a spec is narrowed to a context it does not allow,
    and `ReadBudgetExceededException` when a read needs more than its budget. Both extend
    `ReadRefusedException`, which is not an `IllegalArgumentException`.
  - `ScopedCandidateSearcher` is entity candidate search that takes a scope.
  - **Compatibility: additive.** `StoreCapability`, `ReadCriterion`, `ReadOrder` and
    `ReadBudgetResource` gain entries over time, so a Kotlin `when` or a Java `switch` expression
    over one of them keeps an `else` or `default` branch.

- Evidence types for a caller that assembles model context, in the package
  `com.embabel.dice.evidence`, **EXPERIMENTAL** (shape may change before 1.0). The package is new in
  this unreleased version, and every type in it is marked `@ApiStatus.Experimental`. `EvidenceItem` is
  one claim with its `Citation`, its stored and decayed confidence, its status, its reinforce count and
  temporal metadata, when it was recorded and last revised, the ids and loaded copies of the claims it
  was abstracted from, and a `Retrieval` for each retriever that found it. The sealed `Evidence` type
  has five kinds: `Recorded` claims, a `Derived` conclusion worked out at lookup time with its rule
  and inputs, `Missing` with what was searched, `Conflicting` claims, and `Superseded` for a claim that
  replaced earlier ones. `Conflicting` and `Superseded` are both an `Evidence.Disagreement` with a
  conflict type: `Contradiction` and `Custom` conflicts are `Conflicting`, and `Revision` and
  `WorldProgression` are `Superseded`, whose earlier claims read `SUPERSEDED` when the reviser marked
  them `CONTRADICTED`. A pinned original is never replaced, so a `Revision` or `WorldProgression`
  against one converts to `Conflicting`. `Citation.sameClaimAs` tells claims apart by id and context. `EvidenceConverter`
  builds items and evidence from lists of claims, scored hits, a lineage or a revision contradiction.
  A stored claim, including an abstraction, always converts to an item, a rank is the entry's position
  in the list passed in, and each call reads the clock once. `EvidenceProvider` is the interface a
  lookup implements to return `Evidence`. A null list element throws `IllegalArgumentException` with
  the list name and index. **Compatibility: additive.**

- `Proposition.getLastContentRevision()` returns when a stored proposition's text, mentions or
  confidence last changed, or null when no change is recorded. When one of them actually changes
  (through `withText`, `withResolvedMentions`, `withConfidence`, a reinforcement or a reviser merge),
  the proposition carries one more metadata entry under the new key `DiceMetadataKeys.CONTENT_REVISED`
  (`dice.content.revised`), holding the time of the change as ISO-8601 text. Setting the same value
  again records nothing. A new claim starts without the entry: a draft, a `toDraft()` copy given a new
  id, and a consolidator merge. A `toDraft()` copy, and a draft read from JSON with an id, keeps the
  stored claim's entry, and records a new one when its text, mentions or confidence change, so its
  `contentRevised` moves to the time of that change as `Proposition.withText` does. A caller that
  compares a revised proposition's whole metadata map sees this extra entry.
  **Compatibility: behavioral.**

- **EXPERIMENTAL** (shape may change before 1.0): `InMemoryDriftReportStore` in `dice-metamodel` is a
  `DriftReportStore` for tests and demos that keeps reports in memory. It replaces a report saved
  again under the same schema, version, capture instant and context, applies each read's scope
  before its limit and returns the newest first. **Compatibility: additive.**

- **EXPERIMENTAL** (shape may change before 1.0): `dice-store-conformance` is a published module of
  abstract JUnit suites, one for each DICE store interface, in `com.embabel.dice.conformance`. A
  backend adds it at test scope, extends a suite and returns its store from one method. A failing
  test names a documented behaviour the store does not keep. Nine suites cover `PropositionStore`,
  `ExtractionRunStore`, `PropositionRunLinkStore`, `SweptBaselineStore`, `DriftReportStore`,
  `ChunkHistoryStore`, `CollectorRecordStore`, `CollectorTraceStore` and `ProjectionRecordStore`.
  `AbstractFilteredVectorSearchContractTest` reads the `StoreCapabilities` a store publishes. It
  checks filter-before-K search for a store that lists `FILTERED_VECTOR_SEARCH`, checks only the
  `AFTER_TOP_K` promise for a store that declares that mode, and is reported as skipped for a store
  that declares neither. `ConformanceEmbeddings` and `ConformanceEmbeddingService` give the store
  under test vectors at known angles. `RedirectableEventListener` is the listener a store that is
  built once, such as a Spring bean, is built with. The test points it at the listener each case
  supplies. A subclass written in Java or Kotlin can override any case, for example to turn it off
  with `@Disabled`. JUnit Jupiter is a compile dependency of the module. The user guide page "Verify
  a storage backend" has Java and Kotlin examples.
  **Compatibility: additive.**

- **EXPERIMENTAL** (shape may change before 1.0): a chunk's extraction output can be stored as one
  unit. `PersistUnit` holds the claims, the entities they refer to and an optional extraction run.
  `PersistUnitWriter.write` stores it and returns a `PersistOutcome`: `Stored`, or `Failed` with the
  step that failed, the original exception and the steps whose writes may be left in the store.
  `PersistOutcome.persistedOrThrow()` returns the stored result or throws. A `RuntimeException`
  cause is thrown as it is, and a checked cause is wrapped in the unchecked
  `PersistUnitFailedException`, so a Spring `@Transactional` method rolls back on either.
  `PersistUnitWriter.sequential` makes the writes in order and is all or nothing inside a caller's
  transaction that rolls back on failure. `PersistUnitWriter.inMemory` restores the in-memory
  stores when a unit fails, except relationships already written to the entity repository.
  `IncrementalPropositionExtraction` stores each chunk through a writer, the sequential one unless
  `withPersistUnitWriter` binds another. Its writes, their order and its exceptions are unchanged.
  **Compatibility: additive.**

- Store contract, **EXPERIMENTAL** (may change before 1.0). The new package
  `com.embabel.dice.store` defines `FilteredVectorSearch`, similarity search that applies the
  filter before it picks the nearest K, as an interface that states the rules an implementation
  keeps. A store lists it in a `StoreCapabilities` it publishes through `CapabilityReporting`.
  `StoreCapabilities.find(store, FilteredVectorSearch.class)` returns the store as that interface,
  or null. `StoreCapabilities.describe(store)` returns the descriptor, which also carries a
  `VectorFiltering` mode: whether similarity search filters before or after it picks the nearest
  K. A store that publishes nothing is described as `UNDECLARED`. `VectorSearchRequest` is
  immutable and built with a chain in Java or a block in Kotlin. `forText` and the Kotlin block
  throw `IllegalArgumentException` when the filter names no context. Its `toString`, like those of
  `ReadVectorSearchRequest` and `ReadKeywordQuery`, shows the length of the query text or the
  number of tokens in place of the text or the tokens. Filters and criteria still print as they are.
  `SimilarityScore` is the one similarity scale, cosine similarity from -1 to 1, with a factory for
  each native scale. A store
  that cannot do what it is asked throws `UnsupportedCapabilityException`. See "Store contract"
  in the user guide reference. **Compatibility: additive.**

- Java can name the proposition extractor's builder, process one text without a null check, call an
  extraction strategy with a `java.util.function.Function`, and use the failure breaker. `LlmPropositionExtractor.builder(llm)`
  returns the top-level `LlmPropositionExtractorBuilder`; `withLlm` and its nested builder are unchanged.
  `PropositionPipeline.processText(text, sourceId, context)` is `processOnce` without a history store,
  and its result is not nullable. `ExtractionExecutionStrategy.executeAll` takes a
  `java.util.function.Function` and is a default method, so existing strategies have it.
  `ConsecutiveFailureBreaker.attemptCall` takes a `Callable` and returns a
  `ConsecutiveFailureBreaker.Outcome`. **Compatibility: additive.**
  
- Java can leave out the decay rate and the candidate bakeoff. `Proposition.effectiveConfidence()`,
  `effectiveConfidenceAt(Instant)` and `withDecayApplied()` use the default rate, published as
  `Proposition.DEFAULT_DECAY_K` (`2.0`). `EscalatingEntityResolver.create(repository)` and
  `withoutVector(repository)` build a resolver with no bakeoff. `new EntityMention(span, type)`
  leaves out the resolved id, the role and the hints. The forms that take the extra arguments are
  unchanged. **Compatibility: additive.**

- Java can read the context id of these types as a `String`. `PropositionContradicted`,
  `UngroundedMentionsFound`, `BookmarkKey`, `HashKey`, `ProcessedChunkRecord`, `DreamLoopReport`,
  `CollectorRunContext`, `CollapseUndoCommand`, `DriftReport` and `DriftCheckResult` gain
  `getContextIdValue()`. `CollapseUndoContextMismatchException` gains `getCommandedContextIdValue()`
  and `getActualContextIdValue()`. Each returns the `ContextId` as a `String`, and the typed Kotlin
  properties are unchanged. A public type with a `contextId` property writes it under the key
  `contextId`, with or without Jackson's Kotlin module, and does not write `contextIdValue`.
  `BookmarkKey`, `HashKey`,
  `CollectorRunContext` and `CollapseUndoCommand` also gain a static `of(...)` factory that takes
  the context id as a `String`, because Java cannot call their constructors.
  **Compatibility: additive.**

- A `Proposition` can be built step by step. `Proposition.draft(contextIdValue, text, confidence)`
  returns a `PropositionDraft` with a `with*` step for every value except the context id
  and `toProposition()` at the end, so Java names each value where `Proposition.create` takes eleven
  positional arguments. Each step returns a new draft and leaves the one it is called on as it was.
  `Proposition.toDraft()` starts a draft from an existing proposition. Kotlin has the same steps in
  a block, `Proposition(contextId, text, confidence) { decay(0.1) }`. Validation is the
  constructor's, with the same messages. `Proposition.create` and the constructor are unchanged.
  A Kotlin project that declares its own function `Proposition(ContextId, String, Double, block)`
  resolves that call to the library's entry once it is recompiled. **Compatibility: additive.**

- `PropositionPipeline` checks each mention an extractor returns against the text of its own
  proposition before entity resolution, and emits one `UngroundedMentionsFound` event per chunk
  listing every mention whose span is blank or does not appear in that text, with the reason. The
  comparison uses full case folding and ignores runs of whitespace, Unicode composition and width
  forms, invisible characters, and the typographic variants of quotes and dashes. In scripts that
  put spaces between words, such as Latin, Cyrillic and Greek, the span must sit at word edges, so
  an inflected or plural form, or a name run together with a number, is a different word. A mention
  that names a known entity of the context, by name or alias compared the way entity resolution
  compares them, is grounded when the text names that entity, and when several known entities share
  that name the text must name all of them. A suggested id alone grounds nothing. A mention of
  something the text only implies is ungrounded, with or without an id. By default the mentions are
  kept. `withUngroundedMentions(UngroundedMentionHandling.DROP)` removes them before resolution, so
  they are never resolved, never minted as an entity and not left on the proposition; the
  proposition itself is always kept. **Compatibility: additive.**

- `MentionFilter.validateMentions(proposition, context)` judges all mentions of one proposition in
  one call and returns a `ValidationResult` per mention. The default calls `isValid` and
  `rejectionReason`, so existing filters work unchanged. A mocked `MentionFilter` must stub
  `validateMentions` too, because a mock returns an empty list for it and the pipeline fails the
  chunk when the number of results does not match the number of mentions. `CompositeMentionFilter`
  and `ObservableMentionFilter` pass it on to the filters they wrap. `GroundedMentionFilter` is the
  pipeline's grounding check as a `MentionFilter`, and `PropositionPipeline.withMentionGrounding`
  replaces it. `withMentionFilter(filter, RejectedMentionHandling)` chooses what happens to a
  mention the filter rejects. `KEEP` only reports it, `LEAVE_UNRESOLVED`, which is what
  `withMentionFilter(filter)` does, keeps it on the proposition unresolved, and `DROP` removes it.
  **Compatibility: additive.**

- `ChunkPropositionResult.rejectedMentions` and `PropositionResults.rejectedMentions` list every
  mention a check rejected as a `RejectedMention`, with the chunk id, the position and text of the
  proposition, the reason, the check and what the pipeline did. `ChunkPropositionResult.Success`
  has a six-argument constructor that takes the list, and a four-argument constructor for Java.
  Its five-argument constructor, `copy` and `componentN` are unchanged. `Success` is a regular
  class with those members written out, so `Success::class.isData` is false, and its `equals`
  includes `rejectedMentions`. **Compatibility: additive.**

- A Kotlin DSL for stamping in `dice-metamodel`. **EXPERIMENTAL** (shape may change
  before 1.0): `MetamodelVersion(dictionary) { }` and `DeclaredSchema(dictionary) { }`
  take a receiver block, so the call site is a sequence of statements with no receiver
  prefix and no chain. `governedBy` takes a selector, a set of names, or names written
  out; `aliases { }` declares renames inline through `type(...)` and `property(...)`,
  accumulating names so a rename chain keeps every older one. `@DslMarker` scopes the
  builders, whose constructors are internal and whose lifetime is the block. What comes
  back is immutable. The entries are `invoke` on each companion, the shape
  `embabel-agent` uses for its configured constructors, and are `@JvmSynthetic`, so
  Java sees only the chain.
  **Compatibility: additive.** Two companion entries and two builders. The block
  reaches the same stamp as the chain and as `MetamodelVersion.from`, asserted directly.

- Chained stamping in `dice-metamodel`. **EXPERIMENTAL** (shape may change before
  1.0): `MetamodelStamping`, reached through `MetamodelVersion.stamping(dictionary)`,
  carries the dictionary, the governance selector and the aliases, and finishes as
  either a stamp (`stamp()`) or a declaration (`declare()`). `governedBy` also takes
  a set of type names directly. Every step returns a new stamping, so a partly built
  one can be held and finished more than once.
  **Compatibility: additive.** A new type and one new factory. The three
  `MetamodelVersion.from` overloads and both `DeclaredSchema.from` overloads are
  untouched, and the chain delegates to them, so both spellings produce the same
  stamp. `MetamodelStamping` carries `@JvmOverloads` on its constructor, so Java
  keeps the one, two and three-argument arities.

- `dice-metamodel` module, first slice of schema versioning: `MetamodelVersion`
  content-hash stamping with per-type governance selection, the declared-schema
  opt-in contract, and the `MetamodelVersionStore` contract. Pure JVM.
  **Compatibility: additive.** New module; no existing API touched.

- Declared renames in `dice-metamodel`. **EXPERIMENTAL** (shape may change
  before 1.0): `SchemaAliases`, `PropertySignature.aliases`, and
  `MetamodelVersion.entityTypeAliases`. A declaration states the names a type or
  property used to go by, so a later comparison pairs a rename instead of
  reading it as a removal and an addition.
  **Compatibility: additive.** `contentHash` is unchanged for any schema that
  declares no aliases — the new hash blocks serialize only when non-empty, and
  the pinned golden digest is asserted unchanged, including for a stamp rebuilt
  through the public constructor. The new constructor parameters carry
  `@JvmOverloads`, so the existing `PropertySignature(String, Kind, String,
  Cardinality)` and `MetamodelVersion(String, List, Map, Map, List)` descriptors
  survive. `SchemaAliases` reaches `MetamodelVersion.from` and
  `DeclaredSchema.from` through separate overloads that take it as a required
  parameter, which leaves the shipped one- and two-argument forms and their
  Kotlin `from$default` synthetics byte-identical; widening those functions with
  a third defaulted parameter would have replaced
  `DeclaredSchema.Companion.from$default(Companion, DataDictionary,
  GovernedTypeSelector, int, Object)` with a wider descriptor and broken any
  caller already compiled against it. `MetamodelJavaCompatTest` calls every
  static form. The changed Kotlin synthetic constructor, `copy`, `copy$default`
  and `componentN` signatures on `PropertySignature` are the accepted boundary:
  Kotlin callers recompile, and no consumer holds a compiled reference to them.

- Schema attribution mechanism: per-proposition version is answered through the
  run that produced the proposition (PRODUCED_BY_RUN). The run record carries
  the declared schema's content hash, resolved by the extraction coordinator from
  the host's DeclaredSchemaSource. The `DiceMetadataKeys.METAMODEL_VERSION`
  metadata key is removed; lineage answers per-proposition attribution.
  **Compatibility: breaking.** The key is no longer available; code holding it
  must migrate to extraction-run queries.
- Drivine/Neo4j-backed `MetamodelVersionStore` in `dice-storage`
  (`DrivineMetamodelVersionStore`): stamps persist as `(:MetamodelVersion)` nodes,
  MERGEd on the natural key `(schemaName, contentHash)`, so a re-stamp updates in
  place. `latestVersion`, `versionHistory` and `findVersion` all resolve in Cypher.
  History is ordered by a persisted per-schema sequence, taken off a
  `(:MetamodelSchemaCounter)` node in the same statement that creates the version;
  `savedAt` and `savedAtEpochMillis` are informational, and nothing sorts on them.
  An idempotent re-save leaves the counter and the sequence alone. Concurrent saves
  of one version leave one node. Hosts must declare three uniqueness constraints:
  `MetamodelVersion(schemaName, contentHash)`, `MetamodelSchemaCounter(schemaName)`,
  and `MetamodelVersion(schemaName, sequence)`.
  Declared aliases persist at both levels: the version-level `entityTypeAliases` map
  as its own node property, and a property signature's former names as a fifth
  `aliases` field inside the stored signature. Both are written only when they hold
  something, so an alias-free stamp writes exactly the properties this mapper wrote
  before aliases existed, and a node from that older build reads back as a stamp
  declaring none. Aliases feed `contentHash`, and the mapper recomputes the hash from
  the persisted fields, so a stamp that failed to store them would be unreadable for
  good — pinned by an integration test that writes a row in the old four-field shape
  through raw Cypher and reads it back, one that round-trips a stamp carrying both
  alias kinds, and one that removes the stored alias map and asserts the integrity
  check rejects the row.
  `savedAt` and `savedAtEpochMillis` keep their existing behavior: set on create,
  untouched by a re-save. `dice-metamodel` gains `InMemoryMetamodelVersionStore`, the
  reference implementation of the store contract, promoted from a private class in
  that module's own tests. `AbstractMetamodelVersionStoreContractTest` runs one suite
  against both stores.
  **Compatibility: additive.** New classes, and a new `dice-storage` → `dice-metamodel`
  module dependency; no existing API touched. Stored nodes stay readable: every
  property that existed before keeps its name, meaning, and encoding, and the two
  new alias fields are absent when nothing declares them.
- Schema diffing contracts in `dice-metamodel`: `MetamodelDiffer` compares two declared
  stamps and returns a `MetamodelDiff`, an ordered, canonically sorted list of sealed
  `MetamodelChange` entries. The taxonomy covers property *signatures* as well as names.
  Alongside `EntityTypeAdded`/`Removed`/`Modified` and `RelationshipAdded`/`Removed`, a
  `PropertySignatureChanged` pairs `before` and `after` for a property that kept its name
  and changed value type, cardinality, or value-vs-reference kind, which a name-only diff
  reports as no change at all. `DeclaredObservedDiffer` compares a `DeclaredSchema` against
  an `ObservedSchema` snapshot of a live graph, separating drift (observed but undeclared,
  actionable) from unobserved (declared but empty, normal). That comparison is names-only
  on the observed side: a graph reports labels and relationship types, and cannot report
  declared property shapes. `ObservedSchemaSource` is the SPI a storage backend implements
  in a later slice; `ObservedSchema` is a plain value type, so tests drive the whole
  comparison from a canned snapshot. `StructuralMetamodelDiffer` implements both
  interfaces: deterministic, stateless, no database and no LLM. This slice adds no drift
  runner, no quarantine, no Spring wiring, and no new dependency.
  **Compatibility: additive.** New types in an existing module; no existing API touched.

- Declared renames in the diff, **EXPERIMENTAL** (shape may change before 1.0): five new
  `MetamodelChange` members — `PropertyRenamed(typeName, before, after)`,
  `EntityTypeRenamed(before, after)`, `EntityTypeAliasesChanged(typeName, before, after)`,
  `AmbiguousEntityTypeRename(formerNames, candidates)` and
  `AmbiguousPropertyRename(typeName, formerNames, candidates)`.
  A rename declared through `SchemaAliases` now pairs instead of reading as a removal and an
  addition. Pairing runs on what is left after the ordinary name matching and needs an
  exclusive claim on both sides, among the claims in the running: the old name is claimed by
  one new name alone, and that new name claims one old name alone. A surviving type's alias on
  the removed name, and a property name carrying two signatures, never enter the running and so
  contest nothing. Anything else is contested and pairs nothing — two new
  types both declaring `Person` as a former name, one new type claiming two old names that
  were both live, or claims that chain the two together. The contested names all report as
  ordinary additions and removals, and one `AmbiguousEntityTypeRename` or
  `AmbiguousPropertyRename` carries the whole group, so a declaration the differ set aside is
  visible rather than silent. It reports rather than throws: a schema in this state stamps
  cleanly today, and a caller comparing two historical stamps out of a store cannot edit
  either side. A property name the type-merge path holds two signatures for is out of the
  running before claims are read and falls back to a removal and an addition. Paired
  properties are excluded from
  `EntityTypeModified.addedProperties`/`removedProperties`, and an entry left empty by that
  is not emitted. Type pairing matches the whole accumulated alias set, so a type renamed
  twice still pairs across stamps that aren't adjacent, and it suppresses the
  `EntityTypeAdded`/`EntityTypeRemoved` pair, reporting the type's other deltas under the new
  name. After pairing, the older version is compared modulo the renames the diff found: old
  name for new is substituted in `Kind.REFERENCE` signature targets and in label sets, and
  nowhere else. A delta that vanishes under the substitution folds into `EntityTypeRenamed`,
  and one that survives reports in substituted form (a referrer that moved `A → D` while `A`
  was renamed to `B` reports `B → D`). `Kind.VALUE` type strings are left alone, so an entity
  type named `Date` renaming to `Timestamp` does not rewrite every property declared as
  holding a `Date` value. Rendered relationship descriptors are left alone too, so a
  relationship touching a renamed endpoint still churns as a removal plus an addition; the
  names inside a descriptor are free text and are never parsed. Alias-only edits have
  representations, so an empty diff and an equal `contentHash` keep meaning the same thing: a
  property whose aliases alone moved is an ordinary `PropertySignatureChanged`, and a type's
  is an `EntityTypeAliasesChanged`. Declared former names join the declared side of
  `diffAgainstObserved`, so data still carrying a renamed type's old label is not drift.
  `MetamodelDiff.touchedEntityTypes` covers the new kinds, and contributes both names of a
  rename and every name in a contested claim. `MetamodelDiff` gains four typed accessors —
  `ambiguousEntityTypeRenames`, `ambiguousPropertyRenames`, `addedRelationships` and
  `removedRelationships` — so the only kinds still reached through `filterIsInstance` are
  `EntityTypeRenamed`, `EntityTypeAliasesChanged` and `PropertyRenamed`, whose accessors land
  with the drift slice. A partition test pins the accessors against the change list on a diff
  holding every kind they cover.
  **Compatibility: breaking for external exhaustive `when` expressions.** `MetamodelChange`
  is a sealed interface, and five new members make any `when` over it outside this repo
  non-exhaustive until it handles them. Stated and accepted: the taxonomy is designed to be
  exhausted, and a consumer that silently treated a rename as an unhandled kind would treat
  it as harmless. Nothing else changes for a schema that declares no aliases — pairing and
  substitution are no-ops with an empty alias map, and the existing diff behavior, ordering
  and output are unchanged. Binary compatibility is untouched; consumers recompile.

- Type identity in the declared/observed comparison. `DeclaredSchema.entityTypeOwnLabels` holds
  the label each declared entity type writes onto a node: the declared name cut at its last dot,
  derived through the new `DeclaredSchema.ownLabelOf` helper. A JVM-backed type is declared by its
  class name, so a stamp holds `com.example.Person` while extraction records the mention as
  `Person` and the graph reports `Person` as the label. `diffAgainstObserved` put those two
  spellings side by side, which reported one healthy type twice — as an unobserved declaration,
  and as drift under the very label it was written with. Both directions now match on either
  spelling: a declared type counts as observed when the graph reports its declared name or its own
  label, and the drift exclusion covers the own labels of the declared types, of declared former
  names, and of the known-but-ungoverned types, which reach the check carrying no label set of
  their own. What gets reported is unchanged — an unobserved type comes back under the name the
  stamp declares. Two declared names differing only in their package share one own label and the
  set holds it once, which is what a graph does as well: a label carries no package, so a node
  written under either type reads back the same way. A schema whose declared names hold no dots
  behaves as it did before, pinned by the existing suite.
  Alongside it, `TypeIdentity`, **EXPERIMENTAL** (shape may change before 1.0): the interface a
  host implements to say which declared entity type an outside name means, for names arriving from
  a TypeScript API, an OpenAPI document, or any other system that spells types its own way. This
  slice ships it as a specification — KDoc, a stated contract (total, deterministic,
  round-tripping, many-to-one, exact string matching) and a worked OpenAPI example. Nothing in
  DICE implements it, calls it or wires it; the shipped differ compares on the own-label rule
  above, which covers the graph.
  **Compatibility: additive, carrying one behavioral fix.** One new property on `DeclaredSchema`,
  one new static helper, one new interface; no existing API touched. `contentHash` is untouched:
  own labels are derived on demand and reach no hash. The behavioral part is the fix itself — for
  a host declaring fully qualified type names, a drift check that reported such a type in both
  buckets at once reports it in neither. A host whose declared names hold no dots sees no change.
- Drift checking and quarantine contracts in `dice-metamodel`, plus the default runner and a
  reference sweep. **EXPERIMENTAL** (shape may change before 1.0) — opt-in: a host calls `DriftSweepCapable.sweep()`; nothing quarantines until then.
  **A drift check reports and changes nothing.** `DriftCheckRunner` has one mode:
  `run()` declares, stamps, observes, compares and persists a `DriftReport`, and holds no quarantine
  policy and no proposition store, so no path through it can move a proposition or the swept
  baseline. `DefaultDriftCheckRunner` stamps the declared version into the `MetamodelVersionStore` on
  every run, before writing the report, so a report's `versionHash` always resolves through
  `findVersion`; the write upserts on `(schemaName, contentHash)`, so an unchanged schema costs one
  idempotent write, and it leaves the swept baseline alone. `DriftReportStore` is the durable log,
  kept separate from the version store because stamps and reports have different volumes and
  lifetimes. Every read on it is bounded: `driftReports`, `globalDriftReports` and
  `driftReportsInContext` each take a `limit` and an optional `since`, and none has a default body,
  because filtering a limited page down to one scope in memory applies the limit before the filter
  and can report zero drift while plenty sits in the store.
  **A report carries both halves of the comparison.** `DriftReport` records declared-vs-observed
  drift (`driftedEntityTypes`, `driftedRelationshipTypes`) *and* `declaredDiff`, how the declaration
  itself moved since the last completed sweep, compared with a `MetamodelDiffer` against
  `SweptBaselineStore.sweptVersion`. The second comparison is what lets a property removed or
  narrowed, or a whole type dropped from the declaration itself, show up even when the live graph and
  the new declaration still agree on everything the graph currently holds — declared-vs-observed
  alone is blind to that case, since nothing about the type is undeclared and only its shape moved.
  `DriftReport.quarantineDiff(declaredVersion)` and `DriftCheckResult.quarantineDiff` merge the two
  into the exact comparison a sweep evaluates, so a report can no longer read clean while a sweep on
  the same state would quarantine. `hasDrift` keeps its narrow graph-truth meaning; the new
  `hasAnyChange` answers "would a sweep find anything at all to look at?".
  **Sweeping is a documented SPI a host invokes.** The new `DriftSweepCapable` defines
  `quarantineCandidates(contextId, mentionTypes, limit, afterId)` — bounded by `limit`, confined to
  one *required* `ContextId`, filtered on mention type by the backend, and ordered by proposition id
  so `afterId` is a usable cursor, all three stated as contract requirements in its KDoc —
  `applyQuarantine(decision)`, and `releaseFromQuarantine(propositionId)`, plus a defaulted `sweep`
  that pages through the candidates and persists what the policy flags. A store implements it when
  its backend can honour that, the way DICE's other opt-in store capabilities work; there is no
  whole-graph read and no whole-graph sweep. The mention types come from the new
  `DriftQuarantinePolicy.candidateMentionTypes(diff)`, so the store needs no policy knowledge of its
  own, and the policy contract states the invariant that makes bounded selection sound: a proposition
  whose mention types are all outside that set must evaluate to conforming.
  `PropositionStoreDriftSweep` is the in-memory reference implementation over any `PropositionStore`;
  it reads the one context and does the filter, ordering and page bound in the JVM, which is the part
  a durable backend pushes down. There is no Drivine implementation, and nothing in DICE calls a
  sweep on a timer or from auto-configuration.
  **Quarantine is its own lifecycle status, so the hold has an owner.** `PropositionStatus` gains
  `QUARANTINED`, and a drift sweep moves a stranded proposition there. A quarantine expressed as
  `STALE` plus a metadata note sat directly in the decay path: `DecayStatusPolicy` moves any `STALE`
  proposition back to `ACTIVE` once utility clears the recovery threshold, with no reason check, and
  `DecayManager` persists that. A confident proposition held for schema drift was therefore revived by
  the next decay sweep and held again by the next drift sweep, indefinitely. Recovery from quarantine
  was a side effect of that overlap, with no operation behind it. `QUARANTINED` closes it structurally: reads
  that filter on `ACTIVE` exclude it, `DecayStatusPolicy` never sees a `STALE` to revive *and* returns
  `null` for `QUARANTINED` outright (so a host that widens `DecaySweepConfig.targetStatuses` to every
  status still can't lift a hold), `pruneStale` leaves it alone, contradiction resolution and the
  abstraction pass read `ACTIVE` and never reach it, and the policy's already-quarantined check is the
  status alone — editing the reason metadata by hand releases nothing.
  `ProjectionLineageStaleCascade` treats `QUARANTINED` as terminal alongside `SUPERSEDED`,
  `CONTRADICTED` and `STALE`, so a quarantine still marks derived projection records stale.
  **Release is a real operation, and now the only way out.** `releaseFromQuarantine` restores the
  status a proposition carried before quarantine, clears its quarantine metadata, and announces the
  transition, in one write. The status to restore comes from the new
  `DriftQuarantineKeys.PREVIOUS_STATUS` (`dice.metamodel.quarantine.previousStatus`), which the policy
  writes onto the quarantined copy; a proposition with no usable value there is released to `ACTIVE`.
  Releasing a proposition that isn't quarantined answers `null`, so releasing twice is safe.
  **The swept baseline moves only for a completed sweep.** `sweptVersion` and `markSwept` live on the
  new `SweptBaselineStore : MetamodelVersionStore`, with no default bodies, and the host that ran the
  sweep is what calls `markSwept` once every context is reconciled. Splitting them off is the fix for
  a real hazard: a forwarding default answering `latestVersion` made every store look like it tracked
  a baseline while answering with write order, so a check's own stamp, a scoped sweep, or a crashed
  one each retired a change nothing had swept for. A store that implements nothing here now reports
  `declaredDiff = null` and gets the graph-truth half alone, which is the honest answer;
  `InMemoryMetamodelVersionStore` implements the capability with real swept-state semantics, and
  `latestVersion` alone still gets the wrong answer once a schema's declaration cycles back to a stamp
  it already used (`A` → `B` → `A` leaves `B` as the write-order latest, per `saveVersion`'s existing
  re-save contract, even though `A` is what's declared again).
  Quarantine itself is non-destructive, idempotent, and honors pinning. `DriftQuarantinePolicy`
  returns `QuarantineDecision`s (`Conforming` / `Quarantined` / `AlreadyQuarantined` / `Protected`);
  only `Quarantined` is an immutable `QUARANTINED` copy carrying a reason and the status it came from, for
  the caller to persist — the other three carry the proposition back untouched. A pinned proposition
  a lossy change would otherwise catch comes back `Protected`, untouched, per DICE's cross-cutting pin
  promise, with the same reason text so an operator can still see what it would have caught. The
  shipped `MentionTypeDriftQuarantinePolicy` fires on lossy changes only: a removed type, a type that
  lost labels or properties, or a property whose signature narrowed (type changed, value ↔ reference,
  or cardinality shrank along `ONE` ⊂ `OPTIONAL` ⊂ `SET` ⊂ `LIST`). An inherited label observed in
  the graph counts as declared, so it never quarantines. **Type identity now matches on both
  spellings of a declared name** — the name as declared and the label it writes onto a node
  (`DeclaredSchema.ownLabelOf`) — so a lossy change on a fully qualified `com.example.Person` reaches
  propositions whose mentions say plain `Person`, and a known-but-ungoverned `com.example.Sighting`
  is recognised as the declared type it is. This matches what `DeclaredObservedDiffer` already did on
  the declared side, so the two halves of a check agree about which type is which; a mention matching
  under the other spelling of its own type is ordinary matching and is never reported as a former
  name. Each proposition a sweep quarantines is announced to its `DiceEventListener` as a
  `PropositionStatusChanged`, emitted by the sweep itself so the signal doesn't depend on whether the
  injected `PropositionStore` happens to be wrapped in something like
  `EventEmittingPropositionRepository` — the default auto-configured store isn't. A proposition
  already `STALE` from ordinary decay is a fresh candidate, moves `STALE` → `QUARANTINED`, and a
  later release puts it back to `STALE`. A release announces the transition back. This is what lets a
  listener such as `ProjectionLineageStaleCascade` mark a quarantined proposition's projection records
  stale in turn.
  **The quarantine machinery lives in `dice` core, in `com.embabel.dice.spi`.**
  `DriftQuarantinePolicy`, `DriftQuarantineKeys`, `QuarantineDecision`, `QuarantineResult`,
  `DriftSweepCapable`, `MentionTypeDriftQuarantinePolicy` and `PropositionStoreDriftSweep` sit beside
  `StatusTransitionPolicy` and `SweepPolicy`, because moving a proposition between lifecycle statuses
  is what that package is for. The module dependency now points one way: `dice` depends on
  `dice-metamodel` to read a `MetamodelDiff`, and `dice-metamodel` is a leaf over the agent
  `DataDictionary` again with no view of the proposition model at all. A drift check therefore has no
  type through which it could reach a proposition, which is the structural half of "a check changes
  nothing". `embabel-agent-rag-core` remains a `provided` dependency of `dice-metamodel`.
  **Compatibility: additive on the released surface, with three source-breaking exceptions.**
  `DefaultDriftCheckRunner`'s constructor gains a *required* `metamodelDiffer: MetamodelDiffer`
  parameter (the declared-vs-previous comparison) — every existing caller must start supplying one.
  `QuarantineDecision` is a sealed interface gaining a fourth member, `Protected`, so an external
  exhaustive `when` over it needs a new branch to keep compiling — the same shape of change already
  accepted for `MetamodelChange` in this same Unreleased block. `PropositionStatus` gains
  `QUARANTINED`, so an exhaustive `when` over the enum needs a new branch too; inside DICE there was
  exactly one (`DefaultDreamLoopOrchestrator.statusStrength`, where `QUARANTINED` now ranks above
  every automatic retirement, since letting one overwrite a governance hold would drop the reason and
  the recorded prior status with it), and a host that matches on status exhaustively is the known
  consumer shape, which recompiles. Persistence is by enum *name* throughout (`PropositionGraphMapper`,
  `CollectorTraceRowMappers`, `LineageRowMappers`), so no stored value changes meaning. The
  quarantine types keep their names and move package, from `com.embabel.dice.metamodel` and
  `com.embabel.dice.metamodel.support` to `com.embabel.dice.spi`; they were added in this same
  Unreleased block and have never shipped. Everything else stays additive: `MetamodelVersionStore` is
  unchanged, so every existing implementation — `DrivineMetamodelVersionStore` included — keeps
  compiling untouched, and a backend opts into baseline tracking by implementing `SweptBaselineStore`
  when it is ready; `QuarantineResult` gains a `protected: List<QuarantineDecision.Protected>`
  parameter defaulted to empty, so existing callers of its constructor are unaffected.

- Rename-aware quarantine and a type-widening allow-list in
  `MentionTypeDriftQuarantinePolicy`, **EXPERIMENTAL** (behavior may change before 1.0).
  A declared rename no longer quarantines anything on its own: `EntityTypeRenamed` and
  `PropertyRenamed` are non-lossy per se, and `EntityTypeAliasesChanged` never quarantines.
  A paired property rename whose two signatures also differ is judged on that delta by exactly
  the `PropertySignatureChanged` narrowing rules, so `age: integer LIST` renamed to
  `years: integer ONE` still quarantines. Candidate matching goes through former names: a
  mention type is checked against its own name plus every current type name that used to go by
  it, read off the newer version's whole `MetamodelVersion.entityTypeAliases` map rather than the
  renames this particular diff carries — so a diff that only drops a property from a type renamed
  two stamps ago still reaches data written under the old name. Reading the declaration is safe
  because the reuse-collision refusal already guarantees an alias never names a live declared type.
  A **removed** type resolves from the older version instead, since the newer one has no entry for
  it: deleting `C` outright quarantines data labelled with every name `C` had gone by, excluding any
  the newer version declares as a live type of its own (reusing a retired name is legal once its
  claimant is gone, and data under it is judged as that live type's). Retiring a former name stops
  it matching — retirement says the schema no longer claims the name, and data still carrying it is
  reported by the observed-side comparison as ordinary undeclared drift.
  Former names accumulate, so a type renamed `A` → `B` → `C` declares `{A, B}` and a lossy change
  on `C`, or `C` being removed, quarantines data labelled `A`, `B` or `C` alike — however many
  renames deep the old label sits, and whether or not the rename rides in the same diff as the
  loss. A former name claimed by two live types is checked against both. The quarantine reason
  names which schema type an old name resolved to.
  Alongside it, four value type promotions are now treated as non-lossy: `int` → `long`,
  `float` → `double`, `Integer` → `Long`, `Float` → `Double`. Iceberg defines two of these as safe
  column promotions, `int` → `long` and `float` → `double`; the boxed pair is the same two as a JVM
  dictionary spells them, and Iceberg's reason carries over: every value of the older type has an
  exact representation in the newer one. Primitive-to-primitive and boxed-to-boxed only, so `int` →
  `Long` (boxing) and `Integer` → `long` (nullability) stay lossy, as does every reversal and
  every pair off the list. The list is scoped to `Kind.VALUE`, since one entity type is never a
  promotion of another. It is published as
  `MentionTypeDriftQuarantinePolicy.SAFE_TYPE_WIDENINGS` and pinned by a test that renders a
  real eight-field declaration through `PropertySignature.of`, so a rendering change in the
  upstream dictionary fails the build rather than quietly emptying the list.
  `MetamodelDiff` gains `renamedEntityTypes`, `entityTypeAliasChanges` and `renamedProperties`,
  the same convenience accessors the older change kinds already had.
  **Compatibility: behavioral.** Which change you see depends on whether the schema declares
  aliases. For a schema declaring none, matching is exactly what it was and the only move is
  permissive: a property whose value type went along one of the four allow-listed pairs no longer
  quarantines. Propositions an earlier sweep quarantined for one of those widenings stay
  quarantined — the already-quarantined check runs before any matching and nothing lifts a hold on
  its own, so no stored proposition changes state without an operator. To release them, call
  `releaseFromQuarantine` on those propositions and re-run the check; under the new rule they come
  back conforming. For a schema that declares aliases, matching now reaches
  data under a type's former names, so a proposition mentioning an old type name can newly
  quarantine when the renamed type lost something — which is the point: the old name is what the
  graph stores. Aliases arrive in this same Unreleased block, so no consumer can be in that state
  on a published build. The API is additive: three read-only accessors and one public constant,
  and no existing signature changed.
- Drivine/Neo4j-backed drift persistence in `dice-storage`. `DrivineDriftReportStore` keeps each
  check as a `(:MetamodelDriftReport)` node, MERGEd on the natural key
  `(schemaName, versionHash, capturedAt, contextKey)`, with `contextKey` either `global` or
  `ctx:<id>`, since a Cypher MERGE cannot key on a null. Prefixing every real context keeps the
  encoding injective, so no `ContextId` value can share a key with the global bucket and rewrite its
  scope. All three bounded reads are separate statements that push their scope into the query ahead
  of the `LIMIT`, which stops a schema whose recent history is mostly context-scoped from reporting
  zero global drift while plenty sits in the store. Ordering is newest first by capture instant,
  stored as `(epochSecond, nano)` so both the sort and an inclusive `since` window stay exact below
  the millisecond, with a per-schema `(:MetamodelDriftReportCounter)` sequence breaking exact ties so
  a limited page is repeatable. `DrivineObservedSchemaSource` takes the snapshot:
  `db.labels()`/`db.relationshipTypes()` unscoped, and per context the distinct mention types plus
  the edges whose `sourcePropositions` name that context's propositions. The unscoped path subtracts
  dice's own bookkeeping — every proposition, provenance, lineage, collector-trace and metamodel node
  label, and the `HAS_MENTION`/`DERIVED_FROM`/`SCORED`/`RETIRED_IN` edges — which keeps governance
  from observing the nodes its own last run wrote as domain drift. That subtraction goes by node
  shape: a label is hidden only while every node carrying it matches dice's shape for it, and an edge
  type only while none of its edges carries `sourcePropositions`, so an app governing a type called
  `Source` still sees it reported. `MetamodelSchema` collects the uniqueness constraints these stores
  need alongside the label list the observer excludes, keeping the two in one place. Still no Spring
  wiring; that arrives in the autoconfigure slice.
  **Compatibility: additive.** New classes in an existing module; no existing API touched. Hosts
  that already declared the three `MetamodelVersion`/`MetamodelSchemaCounter` constraints by hand can
  swap in `MetamodelSchema.specs()`, a superset. The drift-report store needs three more:
  `MetamodelDriftReport(schemaName, versionHash, capturedAt, contextKey)`,
  `MetamodelDriftReportCounter(schemaName)`, and `MetamodelDriftReport(schemaName, sequence)`.
- Three corrections to the Drivine drift-persistence slice above, closing gaps a review found before
  the pieces ever reached a released build.
  `DrivineObservedSchemaSource.observe` is now `@Transactional(readOnly = true)`, so the several
  queries a whole-graph or context-scoped observation issues run inside one Neo4j transaction and are
  assembled from it, the pattern `DrivineCollectorTraceStore.findEdgesByRun` already uses for the same
  reason. A concurrent graph write landing between separately-transacted queries could previously
  combine into an `ObservedSchema` describing a graph state that never existed at any single instant.
  This narrows the exposure to Neo4j's own per-transaction read-committed semantics — a write that
  commits while the transaction is still open can still reach a later statement inside it. The
  method's own KDoc states that residual honestly; Neo4j offers no full snapshot isolation to claim.
  Second, `ObservedSchema` gains `entityTypeBasis: EntityTypeBasis` (`GRAPH_LABELS` default,
  `MENTION_TYPES`), stating what kind of name `entityTypeNames` holds. The shared differ was comparing
  a context-scoped observation's `Mention.type` values against the same declared-labels set a
  whole-graph observation's Neo4j labels compare against, so a mention typed `Agent` passed drift
  detection when `Agent` was only a parent label of governed `Person` and nothing declared `Agent` a
  type of its own — an inherited-label escape hatch for undeclared mention types. `DrivineObservedSchemaSource`
  tags its context-scoped observation `MENTION_TYPES`; `StructuralMetamodelDiffer.diffAgainstObserved`
  now compares a `MENTION_TYPES` observation against declared type names and their declared former
  names only, with no widening to inherited labels. Third, `DrivineMetamodelVersionStore` tracks the
  reconciled baseline as a `sweptContentHash` property on the schema's own
  `(:MetamodelSchemaCounter)` node, moved only by `markSwept` and left untouched by an ordinary
  `saveVersion`, the same independence `InMemoryMetamodelVersionStore` already had. A durable store
  answering that question from write order would let every run's own history-stamping write — dry,
  scoped, or crashed alike — silently consume the very signal `DefaultDriftCheckRunner`'s
  declared-vs-previous comparison depends on, a gap the drift-runner slice above called out and
  deferred to this one.
  **Compatibility: additive.** `ObservedSchema` gains a defaulted constructor parameter under
  `@JvmOverloads`, so the pre-existing three-argument constructor survives in the compiled class
  alongside the new four-argument one, confirmed by running `javap` on the compiled class after
  compiling. Every existing Kotlin or Java caller and canned test fixture keeps compiling, keeping
  its prior (`GRAPH_LABELS`) reading. `DrivineMetamodelVersionStore` and `DrivineObservedSchemaSource`
  gain behavior on existing methods; no signature changed. `AbstractMetamodelVersionStoreContractTest`
  gains four `sweptVersion`/`markSwept` cases; the graph store now passes all four, and three of
  them — the null-until-swept case, the independence-from-a-later-new-stamp case, and the
  independence-from-a-later-re-save case — catch a store that answers from write order.

- Three more corrections to the same Drivine drift slice, from a later review round.
  First, a whole-graph observation now asks dice's own propositions for their distinct `Mention.type`
  values, alongside the label catalogue it already read. A mention type reaches `db.labels()` only
  once something projects a node for it, so an extraction that recorded `Ghost` and projected nothing
  left an undeclared type invisible to every unscoped check, while the context-scoped check on the
  same data reported it. The query holds both ends to dice's own shape, so a domain node wearing
  `:Proposition` contributes no mention types. The two kinds of name stay in separate sets:
  `ObservedSchema` gains `mentionTypeNames` (empty by default), `DrivineObservedSchemaSource` fills
  it on the unscoped path, and `StructuralMetamodelDiffer.diffAgainstObserved` judges labels under
  the observation's basis and mention types under the `MENTION_TYPES` rule, unioning what drifted.
  Merging them would have to pick one rule for both, and the label rule reopens what `MENTION_TYPES`
  exists to close: a mention typed `Agent` passing under a schema that governs `Person` with parent
  label `Agent` and declares no `Agent` type. An unscoped check and a scoped one now read mention
  types the same strict way, pinned by a differ test and by an integration pair that puts a
  `(:Person:Agent)` node in the graph and moves only the mention type between them.
  Second, the ownership catalog is derived from the storage definitions themselves, in the new
  `DiceOwnedSchema`, replacing the literal inventory of labels and properties the observer used to
  hold. A node fragment's shape is every constructor parameter dice's writer cannot leave out
  (declared non-null, with no default), so dice's `Source` shape is `key` **and** `kind`, and a
  host's own `(:Source {key: ...})` stays observed where the old key-only shape hid it. A
  Cypher-backed store's shape is the union of the properties its uniqueness constraints name. The new
  `LineageSchema` gives the lineage stores' labels and natural keys one definition site, and both
  stores build their MERGE patterns from it, so the key a record is upserted on and the key its
  constraint protects cannot drift apart.
  Third, `DrivineMetamodelVersionStore` declares `SweptBaselineStore`, the sub-interface the swept
  baseline moved onto, so `DefaultDriftCheckRunner` reads the durable pointer described above and a
  Drivine-backed host gets the declared-vs-previous half of a report once its first sweep completes.
  **Compatibility: behavioral.** `ObservedSchema` gains a fifth constructor parameter,
  `mentionTypeNames`, defaulted to empty under the existing `@JvmOverloads`, so every three- and
  four-argument constructor form survives and any caller that never fills it gets exactly the
  comparison it got before. `DiceOwnedSchema` and `LineageSchema` are new. No signature was removed
  or narrowed. A whole-graph check against a populated graph can report more than it did: mention
  types nothing ever projected, and a domain node sharing a dice label while missing a property dice
  always writes. Both were undetected drift before, so what appears is a real finding, and a scoped
  check's answer is unchanged. Hosts declaring the lineage constraints by hand can swap in
  `LineageSchema.specs()`.

- The bookkeeping exclusion in the Drivine drift slice above is now derived from the storage
  schemas an application registers, and a whole-graph observation counts only labels that carry at
  least one node. **EXPERIMENTAL** (shape may change before 1.0): the whole exclusion surface —
  `DiceStorageSchema`, `diceStorageCatalog`, and `DiceOwnedSchema`'s instance form — is opt-in
  governance wiring that only a host running drift checks touches.
  The exclusion used to come off a hand-enumerated list of three schema objects named in
  `DiceOwnedSchema`, with a KDoc claiming a new node fragment was the one case needing a line. That
  claim held for the three objects named and failed for the fourth object anyone added: a dice store
  arriving in another slice got its labels reported as domain drift on every unscoped check, forever,
  and both guard tests were built from the same list, so neither could see it. `DiceStorageSchema` is
  the contract each store's schema object now implements (`MetamodelSchema`, `CollectorTraceSchema`,
  `LineageSchema`), carrying its specs and the relationship types it writes for itself.
  `DiceOwnedSchema.of(registered)` reads the beans an application registered, and
  `DrivineObservedSchemaSource` takes the result as a required constructor argument, so a store
  landing in a later slice takes part by being registered and needs no edit to the drift machinery.
  `diceStorageCatalog` builds the Drivine catalog off that same bean list, which is what keeps a
  store's constraints and its exclusion from coming apart: one registration produces both.
  The KDoc now states the invariant the design can keep — the exclusion covers every schema the
  application registered, and a store whose schema is registered nowhere stays visible to
  observation, which is the right answer for nodes the application never declared. The four
  `@NodeFragment` classes of the core proposition store, and their `HAS_MENTION`/`DERIVED_FROM`
  edges, are owned unconditionally, since the observation reads propositions and mentions through
  their shapes to answer at all. `INFRASTRUCTURE_LABELS` stays an enumerated list, because a
  library's own bookkeeping has no dice schema to derive from.
  Second, the label side of a whole-graph observation now keeps only labels some node wears.
  `db.labels()` is a catalogue of label *tokens*, and on the `neo4j:2026.05` image these run against
  a uniqueness constraint mints its label there on an empty graph, probed directly. So a host
  declaring constraints for a type it has not populated reported that type as drift on its first
  check after first boot, having stored nothing. Constraint DDL is schema machinery an application
  declared; an observation reports what data the graph holds. The check is one label lookup per
  label, each stopping at the first node it finds.
  Third, both blind guards are replaced by `DiceStorageSchemaRegistrationTest`, in `dice-storage` and
  again in `dice-storage-autoconfigure`. It compares two independent things — every
  `DiceStorageSchema` singleton a classpath scan finds, and the beans the running Spring context
  registered — so a schema object that exists and is wired nowhere fails the build in the slice that
  adds it, and a hand-written `SchemaCatalog.of(SomeSchema.specs())` that ensures a dice store's DDL
  while leaving it out of the exclusion fails too. A matching scan holds
  `DiceOwnedSchema.CORE_NODE_FRAGMENTS` to every `@NodeFragment` in the storage model package. Four
  integration cases discriminate the two rules apart: a registered store's constraint-only label is
  not observed, its own nodes are excluded once they exist, a label no registered schema declares
  still drifts once nodes wear it, and a constraint-minted label nothing wears is not observed even
  though dice owns none of it.
  **Compatibility: behavioral.** `DrivineObservedSchemaSource` gains a required second constructor
  parameter; the top-level `DICE_BOOKKEEPING_RELATIONSHIP_TYPES` is gone, folded into
  `DiceOwnedSchema.bookkeepingRelationshipTypes`, and `DiceOwnedSchema` is a class with `of` where it
  was an object with `NODE_SHAPES`/`LABELS`. All three arrived in this same Unreleased block, so no
  published build carries them. A host wiring the observer registers its dice storage schemas as
  `DiceStorageSchema` beans and passes `DiceOwnedSchema.of(schemas)`; `TestApplication` shows the
  shape. A whole-graph check reports less than it did in one specific way — labels no node wears
  stop appearing — and reports no less about data the graph actually holds. `LineageSchema.specs()`
  gained the three lineage range indexes `DiceStorageAutoConfiguration` used to declare separately,
  so the DDL a graph-backed host ensures is unchanged and the two lists can no longer disagree.

- `dice-storage-autoconfigure` now depends on `spring-boot-transaction`. On Spring Boot 4, a
  `PlatformTransactionManager` bean alone does not activate `@Transactional`: the interceptor that
  reads the annotation lives in that separate module, which was missing here. Every `@Transactional`
  across `dice-storage` — around 78 of them — was silently inert in any application built on this
  autoconfiguration module, running with no transactional guarantees at all despite the annotations
  reading as if it did. `TransactionAutoConfiguration`'s own `@ConditionalOnMissingBean` on
  `AbstractTransactionManagementConfiguration` means it backs off cleanly for a consumer that already
  enables transaction management itself, so this addition is safe to double up on.
  **Compatibility: behavioral.** This is a genuine runtime change on upgrade: `@Transactional`
  methods across `dice-storage` start actually running inside transactions for the first time in
  any consumer using this autoconfiguration. `DrivinePropositionRepository.save`
  is direct proof that activation can expose a latent assumption written against the inert state: its
  dedup path ran a `TransactionTemplate` under an ambient (but previously inert) class-level
  `@Transactional`, with the stripe lock documented as held across the template's own commit. With
  transaction management genuinely active, the template's default propagation joined the now-real
  ambient transaction and deferred that commit past the lock release, reopening the exact race the
  KDoc claimed could not happen, and leaving the constraint-violation recovery path one participation
  away from `UnexpectedRollbackException`. Fixed by giving that `TransactionTemplate`
  `Propagation.REQUIRES_NEW`, so it always commits independently of whatever transaction is already
  open, proven with a test that pins a sibling save into the exact window between the writer's stripe
  lock release and its commit, forcing the overlap deterministically so nothing depends on scheduling
  luck: it fails against the joined-transaction behavior and passes with the independent one, every
  run.

  **Upgrade guidance for consumers of `dice-storage-autoconfigure`:**
  - Audit your own `@Transactional` usage too, alongside dice's own. Any `@Transactional` method in
    your application that quietly relied on nothing actually enforcing it starts running for real the
    moment this dependency lands on your classpath.
  - Do not wrap `GraphDecayManager.materialize`/`materializeAll` in your own `@Transactional`
    boundary. Its KDoc already warned against this, because the sweep's `CALL { ... } IN
    TRANSACTIONS` batching depends on running in its own implicit transaction; that warning had no
    teeth while `@Transactional` was inert, and an enclosing transaction now makes the batched
    Cypher fail outright.
  - `DrivinePropositionRepository.reembedAll()` now genuinely holds one Neo4j connection and
    transaction open for its entire run, including every call out to your `EmbeddingService`. If
    that service is remote or slow, budget for a database connection held that whole time. Write
    locks are a separate, narrower concern: the batch write only starts in `executeBatch`, after
    every embedding has already been computed, so lock contention with concurrent writers is
    confined to that last stretch near the end of the run.
  - `@Transactional(readOnly = true)` is worth knowing the limits of on this Drivine version
    (0.0.79), confirmed by reading the resolved jar's bytecode: `isReadOnly()` feeds a debug log
    line and nothing else, so a write reached through one of dice's read-only-annotated methods is
    still permitted — that part is unchanged. What genuinely does change is a consequence of the
    surrounding `@Transactional` advice becoming real: commit grouping and rollback. Such a write
    now lands inside the same real transaction as everything else that method does and commits
    together with the rest of the call, and a later rollback-triggering exception in that same call
    now rolls it back too. Previously, with no active transaction wrapping it, the write had already
    committed independently and stayed committed whatever happened next. Which exceptions trigger
    that rollback follows Spring's defaults: a `RuntimeException` or an `Error` rolls back and a
    checked exception commits, and custom rollback rules can override either behaviour.
- Spring Boot auto-configuration for schema governance: `MetamodelAutoConfiguration` in
  `dice-storage-autoconfigure`. It registers only when the application supplies a
  `DeclaredSchemaSource` bean, and then wires the loop: version store, drift-report store,
  observed-schema source, the two differ roles, quarantine policy, a `DriftSweepCapable`, the drift
  runner, and a `SchemaCatalog` carrying the metamodel uniqueness constraints. Every wired
  collaborator is `@ConditionalOnMissingBean`, so an application that defines its own keeps it.
  Settings live under `embabel.dice.metamodel`: `enabled=false` removes the beans in one
  environment while the declared-schema bean stays in place, and `drift.mode` is `off` or `observe`
  (the default), which picks whether a `DriftCheckRunner` bean is registered.
  Backend selection follows `embabel.dice.store.type`, the same switch the proposition store reads.
  Under `graph` the Drivine/Neo4j version store, drift log and observed-schema source are wired.
  Under the default in-memory backend an application that declares a schema still starts with no
  `PersistenceManager` anywhere: it gets `InMemoryMetamodelVersionStore`, the differ, the policy and
  the sweep, and it gets no drift log, no observed-schema source and no runner, because there is no
  live graph to observe.
  Nothing in the wiring runs a check or moves a proposition. A check happens when the application
  calls `DriftCheckRunner.run()`, and it reads, compares and writes a `DriftReport` and touches no
  proposition. Quarantine happens when the application calls `DriftSweepCapable.sweep` on a diff it
  decided to act on; there is no scheduler and no property that makes DICE sweep by itself. The
  wired sweep announces each status transition to every `DiceEventListener` bean on the context
  through a `CompositeDiceEventListener`, so a registered `ProjectionLineageStaleCascade` marks the
  projection records derived from a quarantined proposition stale.
  **Compatibility: additive.** No symbol that exists on the previous release changes shape or
  behavior. An application with no `DeclaredSchemaSource` bean sees no change at all. One that
  declares a schema and selects the graph backend needs the metamodel constraints, which the
  module's `SchemaCatalog` bean supplies, and a `PersistenceManager` on the context; a
  `PropositionStore` brings the sweep with it, and its absence leaves the rest of the loop working.

- An operator surface for schema governance. **EXPERIMENTAL** (shape may change before 1.0) — every new public type this change adds is marked `@ApiStatus.Experimental`, the way the extraction stack marks its own unsettled types. Opt-in twice over: the service is wired when a `DeclaredSchemaSource` bean is present, and the HTTP routes appear only when the host also imports `DiceRestConfiguration`.
  Until now the loop produced two kinds of inspectable state — drift reports and quarantined propositions — and offered no way to reach either outside a
  debugger. `GovernanceOperationsService` in `dice` is the one way in: `latestReports` and
  `reportsInContext` read the drift log, `currentDeclaredVersion` reports the declaration in force
  along with whether it has been stamped and which version the last completed sweep reconciled
  against, `runCheck` runs a check, and `releaseProposition` lifts one quarantine hold.
  `GovernanceController` puts it on HTTP under `/api/v1/metamodel` and `GovernanceTools` exposes the
  same five operations as `@LlmTool` agent tools; both call the one service, so the two front ends
  cannot answer differently.
  Reads are bounded: `limit` defaults to 20, must fall between 1 and 200, and a value outside that
  answers `400` naming the bound. `since` takes an ISO-8601 instant. A check reports and moves no
  proposition, so its response carries the full impact a sweep would evaluate — both drift sets, the
  declaration's own movement in `declaredDiff`, and the two merged into `sweepImpact`. A release is
  scoped by the context in its path before it writes, so a proposition in another context answers
  `404` untouched; a successful release restores the status the proposition carried before quarantine
  and answers the state it is in afterwards.
  Wiring: `MetamodelAutoConfiguration` registers the service, under the governance conditions plus a
  `DriftReportStore`, `DriftCheckRunner`, `DriftSweepCapable` and `PropositionStore` on the context.
  It is `@ConditionalOnMissingBean`, so an application that defines its own keeps it and both front
  ends run through that one. Building the context stamps nothing, writes no report and moves no
  proposition.
  `GovernanceController` has no auto-configuration. It joins `DiceRestConfiguration`, the single
  `@Import` a host uses to open any DICE REST surface, and switches itself on when a
  `GovernanceOperationsService` is there to answer the routes — so the governance endpoints follow
  the one REST activation idiom the proposition-pipeline, memory and discovery controllers already
  follow. A host that imports DICE REST and declared no schema starts clean and resolves zero
  `/api/v1/metamodel` URLs; a host that wants the loop with no endpoint open leaves the import out.
  A consumer that declares its own `GovernanceController` bean keeps it, and the shipped one backs
  off. Note that `GovernanceController` still ships in the `dice` jar, so a consumer contract test
  that scans the classpath for `@RestController` classes sees its six routes whether or not any
  context registers them.
  `GovernanceTools` is constructed by the host — `GovernanceTools.asTools(service)` — the way every
  other DICE tool object is. No DICE auto-configuration registers a tool bean.
  Release works one proposition at a time, by design. Nothing in the model ties a quarantined
  proposition back to the report whose application held it: a `DriftReport` carries no identity a
  reason could name, and the reason a sweep writes names the two schemas and nothing about the check.
  Quarantine itself is applied by exactly one thing, a host calling `DriftSweepCapable.sweep`; no
  schedule and no property does it. See `docs/design/metamodel-wiring.md`.
  **Compatibility: additive.** New types only; no existing symbol changes shape or behavior, and an
  application with no `DeclaredSchemaSource` bean sees no change. Nothing appears on an application's
  HTTP surface until it imports `DiceRestConfiguration`.

- Optional source revisions in the `dice` core provenance model, the first slice of DICE #64. **EXPERIMENTAL** (shape may change before 1.0) — opt-in: a store implements `SourceRevisionQueryCapable`.
  `ProvenanceEntry` gains a sixth field, `sourceRevision`: an opaque, provider-defined string,
  non-blank when present, recording which version of a source a claim was read from.
  `SourceLocator.key()` is untouched, so one document read at two revisions is still one source
  identity — one `:Source` node, one "everything from this document" query.
  `SourceRevisionRef(sourceKey, sourceRevision)` is the value that names one version of one source
  for queries and carriage. Equality and dedup follow from the data class, so evidence at two
  revisions over the same span now survives a fold as two entries where it previously collapsed into
  one. Three context-scoped finders arrive on a new opt-in capability interface,
  `SourceRevisionQueryCapable` — `findBySourceKey` (any revision), `findBySourceRevision` (exact),
  and `findRevisionlessBySourceLocator`. Each comes in a `ContextId`-typed form and a plain-String
  form; the typed form forwards to the String one, which is the implementation point, so a backend
  written in either language stays reachable from both. The String forms are abstract, so a backend
  that implements the interface has promised to answer for its own storage, and a backend that
  cannot answer is simply absent from the type: a caller probes with `as?` and handles that absence
  as its own case. `PropositionRepository` carries none of this surface. A shared default body
  written over an ordinary context read would have returned an empty list on any backend that stores
  evidence without projecting it, and an empty list already carries a meaning here — nothing in this
  context cites that source — so an unsupported operation would have read as a false negative.
  `ProvenanceScanningSourceRevisionQueries` supplies the in-memory scan for the stores whose reads do
  carry every entry (`InMemoryPropositionRepository`, `JsonFilePropositionRepository`).
  `EventEmittingPropositionRepository` carries the capability type and forwards to its delegate,
  reporting `supportsSourceRevisionQueries = false` and throwing with the delegate named when the
  delegate it was handed cannot answer. In `dice-storage`, `DrivinePropositionRepository` implements
  the capability and pushes all three predicates into Cypher, because its context read carries no
  provenance at all, and `DerivedFrom` carries the revision as a `DERIVED_FROM` edge property. Two graph-write changes
  come with that, each fixing a way a revision was lost before any query ran. Edges now carry an
  `entryKey` identity and are written by MERGE on it, so one proposition citing one source at two
  revisions stores two rows: relationship-fragment mapping identifies an edge by its endpoints alone
  and collapsed them into one. And exact-text dedup now unions incoming evidence into the winner on
  both the in-process and cross-instance-race paths, so re-extracting the same sentence from a newer
  revision keeps that revision queryable instead of discarding it with the duplicate; an exact replay
  writes nothing. Provenance reads use raw Cypher for the same cardinality reason. One behavioural
  note for hosts that call `save` inside their own transaction: a cross-instance uniqueness race
  still propagates to the caller rather than being recovered internally, because the losing insert
  has already ended that transaction — recovery is the caller's to retry, and `save` recovers by
  itself only when it owns the transaction. `PropositionStore` gains
  the provenance-management operations `provenanceOf`, `addProvenance`, `setProvenance` and
  `clearProvenance`, which previously sat only on `PropositionRepository`, so evidence-sensitive
  callers can depend on the capability without probing for a richer type at runtime. Design note:
  [docs/design/source-revisions.md](docs/design/source-revisions.md).
  **Compatibility: additive, with a scoped ABI boundary.** Source, JSON, and Java
  constructor-descriptor compatibility are claimed: existing Kotlin and Java call sites compile
  unchanged, provenance JSON written before this change loads and round-trips with a null revision,
  and `@JvmOverloads` preserves every concrete `ProvenanceEntry` constructor descriptor while the
  revision adds one on the end. The same holds for `dice-storage`'s `DerivedFrom`, which gains
  `@JvmOverloads` and takes `sourceRevision` and `entryKey` as trailing optional arguments. Full
  Kotlin synthetic constructor and `copy` ABI is **not** claimed for either type: adding a field to a
  data class changes the `copy` and `componentN` signatures and the synthetic `$default` constructor,
  so Kotlin code compiled against an earlier jar must be recompiled rather than swapped in. Stored
  graphs need no migration: a `DERIVED_FROM` edge with no `sourceRevision` reads back as a
  revisionless entry, and an edge with no `entryKey` is adopted in place the first time an exactly
  matching revisionless entry is written. The source queries carry no index hint, so they plan on a
  store that never adopted the optional `(contextId, text)` uniqueness constraint. Pipeline,
  collector, and REST behavior are unchanged; those arrive in the following Wave A slices.
- A source's display label is stored per provenance edge, in `dice-storage`, and read from there.
  Contexts sharing one `:Source` node no longer share a label: each writer's `DERIVED_FROM` edge
  carries the label it supplied, and a provenance read takes `display` from the edge it belongs to.
  Rows written before this change have no edge-level `display` and fall back to the node's label.
  The `DerivedFrom` relationship fragment now carries `display` as a field, so the mapper can build
  and read that per-edge label directly, not only by way of raw Cypher.
- Length ceilings on the externally supplied strings that become stored identity, in
  `SourceIdentityBounds`: `MAX_SOURCE_KEY_LENGTH` (2048), `MAX_SOURCE_REVISION_LENGTH` (1024),
  `MAX_CHUNK_ID_LENGTH` (512), and `MAX_CONTENT_HASH_LENGTH` (256).
  The key and revision are checked while `ProvenanceEntry` and `SourceRevisionRef` are constructed,
  the chunk id and content hash while `ProvenanceEntry` is. Both sit upstream of every hash and
  every indexed write, so a runaway value is refused with an
  `IllegalArgumentException` naming the limit it broke, before any store is touched. The numbers are
  roomy on purpose: 2048 is the practical ceiling browsers and proxies settled on for a URL, 1024
  is the longest real revision token we know of (an S3 object version id), 512 leaves room for any
  chunker-minted chunk id, and 256 comfortably covers a SHA-512 content hash in hex.
  **Compatibility: behavioral.** A caller offering a source key, revision, chunk id or content hash
  longer than its limit now gets a rejection where it previously got an oversized index entry.
  Nothing a real connector emits comes close to any of the four.

- Java can pass a context id as a `String` to more of the API. `ConsolidationPass.runValue`,
  `DreamLoopOrchestrator.consolidateValue` and `consolidateNowValue`,
  `MemoryMaintenanceOrchestrator.maintainValue`, `CollectorRunner.runValue` and `collectValue`, and
  `ChunkHistoryStore.clearByContextValue` each have a `String` form beside the `ContextId` one, and
  `ConsolidationPass.of(name, body)` builds a pass from a `String` function. The new forms are default methods, so existing implementations get
  them, and the `ContextId` forms keep their names. A Kotlin class that already declares a member
  with the same signature as one of these needs `override` on it. `clearByContextValue` calls
  `clearByContext(ContextId)`, so a store that overrides only that method is reached from Java too.
  A store written in Java extends the new `AbstractChunkHistoryStore` and writes
  `clearByContextValue`, which both clear methods reach, so Kotlin code that clears a context
  reaches a Java store as well. A store that overrides neither method clears nothing.
  **Compatibility: additive.**

- `PropositionContradicted`, `UngroundedMentionsFound`, `DreamLoopReport`,
  `CollapseUndoContextMismatchException` and `DriftReport` gain `of(...)` factories that take the
  context id as a `String`. **Compatibility: additive.**

- `ExtractionExecutionStrategy.attemptAll(chunks, extract)` runs an extraction over a list of chunks
  and returns one `ChunkOutcome` per chunk, in the same order. A `ChunkOutcome` has `getChunk()`,
  `getValue()`, `getException()`, `isSuccess()` and `isFailure()`, so a Java caller reads each
  outcome without checking slots for null. `attemptAll` is a default method, so existing strategies
  get it, and `executeAll` is unchanged. **Compatibility: additive.**

- `PropositionDraft.withExactGrounding(List<String>)` sets the grounding to exactly the ids given, in
  order, and an empty list clears it. Where `withGrounding` adds ids, this replaces the list.
  **Compatibility: additive.**

- `LlmPropositionExtractorBuilder` has a public constructor that takes `LlmOptions`, so Java can
  build one directly. **Compatibility: additive.**

- `ConsecutiveFailureBreaker.Outcome` has static `success`, `failure` and `skipped` factories. Its
  constructor stays internal, and now throws `IllegalArgumentException` for values that contradict
  each other, such as a skipped outcome that carries a value. **Compatibility: additive.** Upgrade:
  Java code that called the constructor directly uses the factories instead.

### Fixed

- The reviser's canonical match keeps the letters and digits of every script. Its canonical text kept
  only `a-z` and `0-9`, so it dropped every other letter: "Jörg zahlt" and "Jürg zahlt" were the
  same words, and any two all-Japanese, Thai, Greek or Cyrillic propositions were too, so
  `LlmPropositionReviser` reinforced one into another without asking the model. Each character now
  counts by its own Unicode category: letters, combining marks and digits are kept, NFKC-normalised
  and lower-cased (`Locale.ROOT`), so composed and decomposed forms, and full-width and plain forms,
  still match; any Unicode space separates words; punctuation, symbols and format characters are
  dropped, even where NFKC would spell a symbol as letters ("™", "㎏", "㈱"). The modifier letter
  apostrophe and the variation selectors are dropped too. The same rule decides "the same words" for
  the no-standing rule and session consolidation. This was also the behaviour before standings.
  **Compatibility: behavioral.** Propositions that differed only in non-ASCII letters are no longer
  reinforced into each other. ASCII text comes out as before. Other characters in English text change
  too: accented letters are kept ("Zoë" no longer matches "Zo"); a no-break space or a next-line
  character (U+0085) separates words like a plain space; ligatures, superscripts, circled numbers and
  fractions count as their letters and digits ("ﬁle" matches "file", "5 m²" matches "5 m2" and
  "①" matches "1"; they matched "le", "5 m" and nothing; "½" matches "1/2"). A Turkish dotted
  capital keeps its dot: "İstanbul" no longer matches "istanbul", though it still matches "İSTANBUL".

- Reinforcement never lowers confidence. A stored proposition above a rule's cap keeps its value.
  `LlmPropositionReviser` returned 0.95 for a 0.98 proposition reinforced by a similar one, and 0.99
  for a 1.0 proposition merged with an identical one. **Compatibility: behavioral.** A proposition
  above 0.95 (similar) or 0.99 (identical) keeps its confidence when it is reinforced.

- `RevisionResult.isReplay` tells whether a merge or reinforcement left the stored proposition as
  it was, because the stored one already held all of the new proposition's evidence, as when the
  same chunk is processed again. `replayedCount` on a chunk or run result counts them, since
  `propositionExtractionStats` leaves replays out. The pipeline's per-run log line and a chunk
  result's `infoString` include the count. **Compatibility: additive.**

- A proposition that brings no new evidence does not reinforce. When the stored proposition already
  holds all of the new one's grounding, provenance entries and source ids, `LlmPropositionReviser`
  and `DefaultMemoryConsolidator` leave the stored proposition unchanged: the same confidence,
  decay, `reinforceCount` and timestamps, so the decay clock is not refreshed. The reviser's result
  is still `RevisionResult.Merged` or `RevisionResult.Reinforced`, with `revised` equal to
  `original`. The pipeline emits no `PropositionMerged` or `PropositionReinforced` event for such a
  replay, and `PropositionExtractionStats` does not count it. A configured `TrustScorer` is not
  called for it.
  A proposition that names no source counts as new evidence, unless it has the stored proposition's
  own id, which is the stored proposition meeting itself and changes nothing. When propositions
  carry no provenance entries, their grounding ids alone identify the source, so a host that grounds
  every observation in one id reinforces once. `propositionsToPersist()` lists each stored
  proposition once, as the last copy the results produced for it, and leaves out a replay of a
  stored proposition that another result in the same chunk or batch changed or contradicted, so
  saving the list keeps that change. **Compatibility: behavioral.** Processing the same chunk
  twice, with the same chunk id and text, counts once. A host that relied on a second pass over
  the same chunk to raise `reinforceCount` or confidence sees no change from that pass.

- Within one `PropositionPipeline` run, a proposition is revised against the latest copy of a
  stored proposition that earlier results in the run produced, not the stored copy. When two
  propositions in one chunk, or in two chunks of one `process` call, back up the same stored
  proposition, the second result's `original` is the first result's `revised`, and the saved
  proposition keeps both propositions' evidence and counts both reinforcements. It used to keep
  only the last one's. `PropositionReviser.reviseAll` does the same for the propositions it is
  given, in both its default and in `LlmPropositionReviser`. **Compatibility: behavioral.**

- A contradiction is the copy saved for the stored proposition it contradicts, even when a merge or
  reinforcement of that proposition in the same chunk or run applied first. `LlmPropositionReviser`
  applies fast-path merges before the propositions it sends to the model but returns results in
  input order, so a contradiction classified by the model could come back before a merge it built
  on, and `propositionsToPersist()` listed the merged `ACTIVE` copy as final. Saving it undid the
  contradiction. **Compatibility: behavioral.** The saved proposition is `CONTRADICTED` and keeps the
  merge's evidence.

- `PropositionPipeline.processOnce` and `processText` leave a proposition untouched when it already
  holds every `additionalGrounding` id. They stamped `metadataRevised` on it. They add
  `additionalGrounding` ids before revision, so an id the stored proposition does not hold
  reinforces it once, even when the text and source id are unchanged. They add the ids again to
  what revision returns, before it is counted, reported or saved, so a custom reviser that hands
  back the stored copy without them does not drop them. **Compatibility: behavioral.**

- `DefaultMemoryConsolidator` carries the session proposition's provenance entries and source ids
  onto the proposition it reinforces and adds one to its `reinforceCount`. It kept only the
  grounding. Session propositions that match the same stored proposition fold into it in order, and
  `ConsolidationResult.reinforced` holds one entry for that stored proposition. It held one entry
  per session proposition, each built from the stored copy, so saving them kept one and lost the
  rest. A stored proposition that already held all of that evidence is left out of `reinforced`.
  Session propositions that merge with the same stored proposition make one `PropositionMerge`,
  whose sources are that stored proposition and each of them in order. Each one made its own merge
  before. A proposition it merges carries the grounding, provenance entries and source ids of every
  proposition it was merged from, and its four timestamps are one instant.
  **Compatibility: behavioral.** `reinforced` and `storedCount` can be smaller.

- `DefaultMemoryMaintenanceOrchestrator` and `DefaultDreamLoopOrchestrator` read the stored
  propositions they consolidate against with `query(query, withProvenance = true)`. A graph store's
  plain query leaves provenance entries out, so a session proposition whose provenance the stored
  one already held still raised its confidence and `reinforceCount`. **Compatibility: behavioral.**
  A cycle reads provenance for every active proposition in the context, which costs extra reads on
  a graph store. The dream loop's change-volume check still uses the plain query. A test double
  that stubs only `query(query)` must also answer `query(query, withProvenance)`.

- `DefaultMemoryConsolidator` checks its settings in its constructor and throws
  `IllegalArgumentException`. `promotionThreshold` and `similarityThreshold` must be 0.0 or greater
  and not NaN. A value above 1.0 is accepted and means never promote, or never match.
  `reinforcementBoost` must be between 0.0 and 1.0. A negative boost failed inside `consolidate`,
  when the lowered confidence left the valid range. **Compatibility: behavioral.** A host that
  passes a rejected value fails at construction.

- A `PropositionDraft` that sets only `created` no longer copies it into `contentRevised`,
  `metadataRevised` and `lastAccessed`. `contentRevised` now takes the build moment, as the
  `Proposition` constructor does, and the other two follow it, so an imported fact stops decaying by
  its whole age the moment it is built. An unset `created` takes the earliest time that is set and is
  never after `contentRevised`, and an unset `metadataRevised` follows `contentRevised`, so a draft
  that sets only `contentRevised`, as an import does, still gets all four times from it.
  **Compatibility: behavioral.** Upgrade: to keep `created` as the decay anchor, set
  `contentRevised` as well as `created`.

- Reading a `PropositionDraft` from JSON that leaves out a key now gives that key the value
  `Proposition.draft` starts with, such as an importance of 0.5, with or without Jackson's Kotlin
  module. JSON without `contextId`, `text` or `confidence` fails the read with a message naming the
  key. **Compatibility: additive.**

- Four `dice-storage` stores keep behaviour their interfaces document.
  `DrivineChunkHistoryStore.clearAll` removes every processed chunk in every context. It inherited
  the interface default, which removes nothing. `DrivineCollectorRecordStore.runs` returns run
  headers in the order they were first recorded. Its query had no ordering. Each header takes the
  next number from a `(:CollectorRunCounter)` node when it is first recorded.
  `DrivineCollectorTraceStore.findDecisionRetiring` picks the newest decision by the instant in
  `createdAt`. It ordered the stored text, and text order differs from time order for two instants
  in the same second. `DrivineDriftReportStore` stores a report's `declaredDiff` as JSON and reads
  it back. It dropped the diff on save, so a stored report read back with no declared diff. The JSON
  carries a format version, currently 1, and a read refuses any other version.
  **Compatibility: behavioral, `dice-storage` only.** A host that calls `ChunkHistoryStore.clearAll`
  on the graph store loses its chunk history, as the interface documents. Stored data needs no
  migration. A run header written by an earlier build has no number. Those headers come first,
  ordered by finish instant, or start instant for a header with no finish, then by run id. A
  decision written by an earlier build is ordered by the `createdAt` it already holds. A drift
  report written by an earlier build reads back with no declared diff. `LineageSchema` declares a
  uniqueness constraint on `CollectorRunCounter.name`. A host that declares the lineage constraints
  by hand adds it. A host that rolls back to an earlier build keeps the counter node. That build
  lists `CollectorRunCounter` as an unknown entity type in a whole-graph drift check, and deleting
  the node would restart numbering at 1 on the next upgrade.

- `MetamodelAutoConfiguration` and the metamodel wiring tests referenced the drift quarantine types
  at their former home in `com.embabel.dice.metamodel(.support)`. They moved to
  `com.embabel.dice.spi` in the `dice` module when quarantine was given its own
  `PropositionStatus.QUARANTINED`, and the wiring was left pointing at the old package, so
  `dice-storage-autoconfigure` did not compile from clean. The affected tests also still asserted
  `PropositionStatus.STALE` after a drift sweep. Imports corrected and the post-sweep assertions
  moved to `QUARANTINED`. **Compatibility: additive.** No shipped symbol changes; the module now
  builds from a clean tree.

- `DuplicateCollectorStrategy` records a `CollectorDecision` for every component it collapses, given
  a `CollectorTraceStore`. It takes the store as a third, optional constructor argument, the same
  way `MultiSignalCollectorStrategy` does, and implements `RunAwareCollectorStrategy` so it sees the
  run id. Before this, a sweep run with the duplicate strategy wrote `CollectorRecord` rows naming
  the survivor and no decision at all, so `undoSingleCollapse` and anything reading
  `CollectorTraceQuery.findDecisionForProposition` found nothing to reverse: the collapse was
  applied and could not be undone. Each decision carries one `RetiredProposition` per loser with the
  grounding, provenance refs, evidence keys, source ids and prior status the merging sweep folds
  onto the survivor, computed by the same rule the multi-signal strategy uses (only what the
  survivor did not already hold). The cluster similarities are recorded as candidate edges and the
  union-find components as components, so a duplicate run reads back through the trace endpoint
  like a multi-signal one. A blank run id (the read-only `collect()` path) still records nothing.
  **Compatibility: additive.** The existing one- and two-argument constructors are unchanged via
  `@JvmOverloads`, and a strategy built without a trace store behaves exactly as before. A host that
  wants duplicate collapses to be undoable passes its `CollectorTraceStore` bean when it builds the
  strategy.

- `:Source.display` in the graph projection is write-once. A `:Source` node is global — one locator
  key is one node across every context that cites it — and `display` used to be refreshed on every
  write, so whichever writer ran last owned the label every other context read. It is now set on
  create only. Identity is unaffected: `display` has never participated in `SourceLocator.key()`, and
  each writer's evidence still lands on its own `DERIVED_FROM` edge.
  **Compatibility: behavioral, `dice-storage` only.** An existing `:Source` node keeps the label it
  currently has, and a later write leaves that label alone.

- One evidence-key codec across the `dice` core and the graph, plus the storage proofs that go with
  it (second slice of DICE #64). `com.embabel.dice.provenance.ProvenanceEvidenceKey` is now public:
  `dice-storage` keys each `DERIVED_FROM` edge by the string it mints, so a stored graph row and a
  recorded fold reference are the same string for the same piece of evidence. Storage previously
  carried its own copy of the encoding; the two framed the same fields in the same order and differed
  only in the version prefix, and each being `internal` to its own module meant nothing could catch a
  drift between them. A golden-literal test now pins the `v1` bytes, so the format cannot move under
  its own version label; each frame's length counts the value's UTF-8 bytes, and a non-ASCII golden
  literal pins that too. Source-identity collisions are rejected in two places: under the `MERGE` that
  upserts the shared `:Source` node, which is what separates two writers introducing one colliding key
  at the same time, and in a preflight over the whole batch before the first write, which keeps a
  rejected write from changing anything and also rejects a single write carrying two structurally
  different locators under one key. Evidence for behavior that was previously asserted only in prose:
  the source finders are EXPLAINed as the repository binds them, and seek the `contextId` range index
  before expanding provenance where that index exists, falling back to a label scan and still
  answering where it does not; `delete` takes every edge of a proposition citing one source at
  several revisions and prunes only the sources left with no citations; a repeated or concurrent
  write of one revision stays one relationship; a pre-`entryKey` edge is claimed only by an exactly
  matching revisionless entry; and the source-identity guard rejects two structurally different
  locators sharing one key, checked two ways — a preflight over one write's own batch, and a check of
  whatever the `:Source` node already holds. `ConnectorRef` escaping its connector id
  (`fix(provenance): escape connector ids so ConnectorRef keys are injective`, main) closed the
  *batch-internal* half's trigger: the pair of tuples `dice-storage`'s tests used to exercise it with
  now render distinct keys, so that half's coverage now pins distinct sources and coexisting evidence
  instead of a rejection. The *stored-vs-incoming* half is not dead: a store that predates that fix
  can still hold a `:Source` node keyed the old, ambiguous way, and a current write naming a
  structurally different locator that renders the same key is rejected against it —
  `dice-storage`'s coverage now seeds exactly that legacy shape and pins the rejection. Design note:
  [docs/design/source-revisions.md](docs/design/source-revisions.md).
  **Compatibility: additive.** `ProvenanceEvidenceKey` widens from `internal` to public, which adds
  API rather than removing it; the format it encodes is unchanged and already carried a `v1` version
  prefix, and a reader meeting a version it does not know matches nothing rather than guessing. A
  stored `entryKey` now carries that prefix, where the storage-local copy of the encoding omitted it.
  Released graphs are unaffected — the `entryKey` property itself is part of this same unreleased
  block, so no released DICE ever wrote one, and an edge with no `entryKey` is still adopted in place
  by an exactly matching revisionless entry. A graph written by a build of the previous entry in this
  block holds prefix-less keys that this build does not recognise, and re-saving that evidence adds a
  second edge for it; clearing such a development store is the whole of the fix.

- `CollectorTraceQuery.findDecisionRetiring(propositionId)`: the newest decision in which a
  proposition was a retired member, never one it survived. `findDecisionForProposition` answers
  either side of a merge, so after A was folded into B and B into C, undoing B out of C could find
  the decision where B survived and refuse. Both `undoSingleCollapse` overloads and `findRetirement`
  now look up by retired member; `DrivineCollectorTraceStore` orders by `createdAt` and
  `InMemoryCollectorTraceStore` keeps recording order.
- `ProvenanceSubtractionCapable.subtractFoldedEvidence(propositionId, provenanceRefs, grounding,
  sourceIds)`: the whole fold a collapse carried comes off in one atomic step, and
  `subtractProvenance` is now a default over it with empty grounding and source ids. The guarded
  undo calls it once and never saves the survivor, because a replacing `save` after the subtraction
  wrote the undo's copy back over evidence another writer added in between. `InMemoryPropositionRepository`
  does it in one `compute`; `DrivinePropositionRepository` in one statement that deletes the named
  edges, prunes orphaned sources and rewrites the `grounding` and `sourceIds` lists together.
  **Compatibility:** `findDecisionRetiring` and `subtractFoldedEvidence` are new abstract members on
  experimental SPI interfaces in an unreleased train. An implementor outside DICE adds both; an
  existing `subtractProvenance` override keeps compiling as an override of the new default.
- Precise undo of a collapse that folded revisioned evidence (third slice of DICE #64).
  `RetiredProposition` gains `foldedProvenanceEvidenceKeys`, one `ProvenanceEvidenceKey` per entry a
  fold actually added to the survivor, and `MultiSignalCollectorStrategy` records it. Recording by
  locator key alone was wrong in two ways, both now fixed: a loser citing `r2` of a document the
  survivor already cited at `r1` shares that survivor's locator key, so the fold recorded nothing and
  `r2` stayed on the survivor after an undo; and a bare locator key matches revisionless evidence
  only, so a recorded ref could not reach a revisioned entry either. `undoSingleCollapse` now
  subtracts the whole fold through `subtractFoldedEvidence`, which names the evidence refs, grounding
  and source ids to remove and takes them off in one step, saving nothing over the survivor
  afterwards. The ordinary `save` on the graph backend appends provenance and deletes no edge, so the
  folded rows used to outlive the undo, and the authoritative replace that would remove them has to
  name what *stays*, silently discarding evidence a concurrent extraction added since the read.
  `DrivinePropositionRepository` performs it with one statement that deletes the named edges and
  prunes only their orphaned sources; the entry below moves the operation onto its own capability
  interface and states its atomicity. Undo also reads both the survivor and the retired proposition
  before writing anything, so a collapse whose participants have since been deleted leaves nothing
  half-written. It also authorizes on two conditions rather than trusting the trace: the collapse
  must be one the collector applied *into this survivor*, and it must still be in force.

  The first condition needed a fact nothing recorded, so `CollectorRecord` gains `mergedIntoId` —
  the survivor a sweep actually folded a proposition into, written by `DefaultCollectorRunner` only
  after the merge is saved. Three different outcomes used to be indistinguishable from an applied
  merge: a `StatusTransitionSweepPolicy` retirement, the fallback retirement the runner performs
  when a merge target has vanished or is no longer active, and a member marked as a duplicate of
  several survivors by different strategies, where only one merge ran. All three now leave
  `mergedIntoId` null or naming the real target. The field is written identically on every record a
  run writes for a proposition, which matters because `DrivineCollectorRecordStore` MERGEs on
  (`propositionId`, `runId`) and keeps one row per member per run while the in-memory store keeps
  one per mark — reading a merge target off a mark gave different answers on the two stores.
  `undoSingleCollapse` takes a `CollectorRecordStore` and requires a non-dry
  run and a record naming this survivor as the applied target.

  The second condition is that the undo has not already run, which needed a second new field:
  `CollectorRecord.undoneAt`, stamped by `undoSingleCollapse` when it finishes. Audit records never
  expire, so without it a member re-retired later by anything at all — a decay sweep, a second
  collector run — would re-arm the original undo and let it subtract that run's evidence a second
  time, taking evidence the survivor had since re-gained and clobbering the newer retirement. A
  store keyed by (proposition, run) updates its row in place; one that appends leaves the original
  beside the stamped copy, and any stamped record for the pair settles it. Replaying a collector
  outcome no longer erases the stamp — `DrivineCollectorRecordStore` writes it through `coalesce`,
  and `CollectorRecordStore.record` states that requirement for other implementations. The stamp is
  written after the survivor's evidence comes off but before the member's status is restored, so
  every interruption of an undo is recoverable: before the stamp a retry re-runs the whole thing
  (the subtraction is recomputed from current evidence, so it removes nothing twice), and after it a
  retry completes the restore alone and touches no evidence. Recognising that half-finished state
  needs the record to say where the collapse left the member and no other run to have *written* the
  member since — counted over `TRANSITIONED` and `HARD_DELETED` records from non-dry runs, since a
  `SKIPPED` record states a run left it alone and a dry run changes nothing. The member's own status is checked as
  well, and is all a caller without records has. It costs one deliberate false
  refusal — a member whose undo has not run and which has since revived to its prior status reads as
  never retired, and refusing leaves evidence alone where accepting could delete it silently. A
  sibling's folded refs are held on the survivor only until that sibling's own undo has run — read
  from its `undoneAt` when records are supplied, so a sibling undone and then retired again by a
  later run no longer reads as still participating — and undoing every member of a shared fold
  returns the survivor to its pre-collapse evidence instead of pinning the shared entry forever.
  The survivor is never written through `save`, so a decorator such as
  `EventEmittingPropositionRepository` announces the member's restore and nothing for the survivor,
  and a replacing backend cannot put back evidence another writer added after the subtraction.
  `DrivineCollectorTraceStore` persists and reads the new field. Tests fold a
  revisioned loser into a survivor, undo, and assert the survivor's evidence and its `DERIVED_FROM`
  edge count are exactly what they were before the fold, in memory and against Neo4j. Design note:
  [docs/design/source-revisions.md](docs/design/source-revisions.md).
  **Compatibility: additive, with the same scoped ABI boundary as the first slice.** `@JvmOverloads`
  on `RetiredProposition` preserves the five-argument Java constructor descriptor and adds one on the
  end; full Kotlin synthetic constructor and `copy` ABI is not claimed, since adding a field to a
  data class changes `copy`/`componentN` and the synthetic `$default` constructor. Stored traces need
  no migration: a `:CollectorRetired` row written before this change has no
  `foldedProvenanceEvidenceKeys` property, reads back with an empty list, and undoes at locator
  granularity exactly as it did. Evidence keys are left out of the JSON view of a trace, so existing
  trace JSON is unchanged and a trace that goes through JSON comes back undoing at locator
  granularity. Three behavioural notes for hosts: undo now issues a `subtractProvenance` call *before* the
  survivor's `save`, so a custom `PropositionStore` sees that call — and gets the documented
  read-modify-write default unless it overrides — while the event a save decorator publishes
  describes the survivor's final state; undo writes to the record
  store when one is supplied, re-recording the run's row for the member with `undoneAt` set between
  the survivor's writes and the member's restore; and an undo returns null having written nothing
  when a survivor or retired member no longer exists, when the collapse cannot be shown to have been
  applied into this survivor, when that collapse has already been undone, or when the member is not
  currently retired — where it could previously have saved the reduced survivor first. A survivor
  deleted between the undo's read of it and the subtraction is caught at the subtraction, which
  answers null for a proposition the store no longer has: the undo ends there rather than saving
  back the copy it read, which would recreate the deleted proposition with the folded evidence still
  on it. The member stays retired, no stamp is written, and the null return says truthfully that no
  restore happened. How much of the run that covers depends on the store: the graph backend's
  override answers from a read taken after its one-statement delete, so its null is exact and only
  the gap before the survivor's `save` stays open, while the read-modify-write default — on a store
  inheriting `setProvenance`'s default too — can recreate the survivor inside its own subtraction
  and can hand back a proposition its first read saw. A
  deletion later than the store's last look is not detected, and the survivor is recreated by an
  upserting `save`; the design note records the residual per path and what closing it would take. An undo
  interrupted after its stamp resumes by restoring the member only, without re-deriving evidence.
  `undoSingleCollapse` gains a `CollectorRecordStore` parameter; the entry below makes it required
  and reshapes the parameter list, so read that entry for the call-site impact.
  `CollectorRecord` gains trailing optional `mergedIntoId` and
  `undoneAt` fields, keeping every existing constructor and `of(...)` descriptor through the
  `@JvmOverloads` already on both; audit rows written before this change carry neither property and
  read back as no merge and no undo, which is the right answer for a graph that predates them. Undo
  now reads each sibling of a collapse, so a decision with many retired members
  costs one extra read per
  member.

- Collapse undo fails closed (fourth slice of DICE #64). Three ways it could previously act on
  something the caller had no standing to reverse are shut, and the store operation it depends on
  becomes an explicit promise.

  **The undo names its context.** `undoSingleCollapse` took a survivor id and a retired id, so ids
  found anywhere at all could reverse a collapse in a context the caller has no business writing to,
  and every deployment that cared had to write its own ownership check in front of the call — the
  assistant does exactly that today. The parameters are now a `CollapseUndoCommand(contextId,
  survivorId, retiredId)`, and both propositions must live in that context. One that does not throws
  `CollapseUndoContextMismatchException`, which carries the commanded context, the offending
  proposition and the context that really owns it, and is thrown before either proposition is
  written, so the other context is left as it was.

  **A record store is required, and a dry-run record never authorizes.** Passing no
  `CollectorRecordStore` used to skip the "did the collector really apply this merge" question
  entirely and fall back on the member's status, which a later unrelated retirement satisfies just
  as well — a decay sweep moving the member ACTIVE to STALE after a dry-run preview was enough to
  arm an undo that then stripped a revision the survivor held for its own reasons. A null store now
  throws `CollapseUndoConfigurationException` naming the missing store, before any read. The
  authorizing record has to be live: `CollectorRun.dryRun` on the run header is how a preview is
  marked, and a dry-run header refuses whatever its records say. Three tests share one world state
  and vary only the audit trail — no store refuses, a dry-run record refuses, a live record
  proceeds — and each refusal asserts the survivor's evidence, the member's status and the absence
  of an `undoneAt` stamp.

  **Evidence subtraction becomes an atomic capability.** `PropositionStore.subtractProvenance` and
  its read-modify-write default are removed, replaced by `ProvenanceSubtractionCapable`, an opt-in
  interface alongside `SourceRevisionQueryCapable`. Its contract states what a shared default body
  could never deliver: the read of the current entries and the write of what survives land as one
  step, evidence another writer adds while a subtraction is in flight survives it, and subtracting
  the last entry from a proposition somebody already deleted answers null and writes nothing.
  `supportsProvenanceSubtraction` reports the runtime truth for a decorator that forwards.
  `InMemoryPropositionRepository` implements it over `ConcurrentHashMap.compute`, which holds the
  key for the whole operation, and gets an `addProvenance` override on the same primitive so the
  pair is race-free; `EventEmittingPropositionRepository` carries the capability type and forwards
  to its delegate, reporting false when the delegate it was handed lacks it. Undo requires the
  capability and refuses with `CollapseUndoConfigurationException` when the store cannot answer.
  `ProvenanceSubtractionAtomicityTest` races a subtraction against an addition on one proposition
  over 200 rounds with real threads and a start latch, and asserts both effects survive; the
  read-modify-write shape it replaced loses the addition on the first round.

  **Compatibility: one deprecation and one source-level break**, both with a mechanical migration.

  *`undoSingleCollapse`'s parameter list.* The four-argument form stays, marked `@Deprecated`, with
  the body it shipped with: it checks neither context ownership nor the audit records, so a caller
  still on it keeps the behavior it had and gets a compiler warning naming the guarded form. It is
  removed in the next minor release. Migration:

  ```kotlin
  // before
  undoSingleCollapse(traceQuery, propositionStore, survivorId, retiredId)
  // after
  undoSingleCollapse(
      command = CollapseUndoCommand(contextId, survivorId, retiredId),
      traceQuery = traceQuery,
      propositions = propositionStore,   // must be ProvenanceSubtractionCapable
      collectorRecords = collectorRecordStore,
  )
  ```

  A caller with no `ContextId` to hand has to obtain one, which is the point: without it the call
  had no way to say whose collapse it was reversing. A caller with no `CollectorRecordStore` has to
  wire one; passing null compiles and throws, so the gap surfaces immediately. The known downstream
  caller already resolves the user's context and checks both propositions against it before calling
  in — the migration hands the SPI the work that service was doing by hand, and its own checks can
  stay or go.

  *`PropositionStore.subtractProvenance`.* Removed along with its read-modify-write default. A store
  that declared `override fun subtractProvenance` stops compiling until it declares
  `ProvenanceSubtractionCapable` and drops the `override`. `DrivinePropositionRepository` is adapted
  in this change: its body already deleted the named `DERIVED_FROM` edges in one statement and read
  once afterwards, so it satisfied the new contract before the contract existed, and only the
  supertype list moved. A store that never mentioned the operation compiles unchanged, and gains
  nothing at runtime: absent the capability, undo refuses, where a racy fallback would have written
  silently.

  No stored data changes, and nothing in the provenance, trace or audit record shapes moves. Design
  note: [docs/design/source-revisions.md](docs/design/source-revisions.md).

- Capability honesty in the event-emitting decorator. `EventEmittingPropositionRepository` is now
  generic over its delegate, carrying `ProvenanceSubtractionCapable` only when its delegate does,
  through `ProvenanceSubtractingEventEmittingPropositionRepository`. The base type drops the
  provenance-subtraction surface. The same factory shape that built a `SourceRevisionQueryCapable`
  wrapper picks the capability-matching shape, so a caller's `as? ProvenanceSubtractionCapable` or
  `as? SourceRevisionQueryCapable` probe on the wrapper answers the way it answers on the delegate.
  **Compatibility: source-breaking** for a caller that held the base `EventEmittingPropositionRepository`
  type and called `subtractFoldedEvidence` on it. Direct constructor calls and `wrapping` calls keep
  compiling; a caller that needs the operation must hold the typed shape `ProvenanceSubtractingEventEmittingPropositionRepository`
  or probe with `as?`.

- Source revisions reach the extraction entry points, the pipeline stamp, and the REST surface
  (fourth and last Wave A slice of DICE #64). `SourceAnalysisContext` gains `sourceRevision`, and it
  is the only channel a revision travels on: every entry point builds a context, and the context's
  `init` requires a `sourceLocator` whenever a revision is set and requires the revision's
  `sourceKey` to equal that locator's key. One check therefore covers every caller, and the
  content-hash locator the pipeline falls back to when no locator was supplied can never acquire a
  revision. `PropositionPipeline` stamps the revision onto each `ProvenanceEntry` it writes.
  `IncrementalPropositionExtraction` takes a locator and a revision on an `ExtractionRequest`,
  described in the extraction-profiles entry below: `rememberText` and `rememberFile` each gain one
  overload taking it, and the two signatures they already had are untouched. Supplying a revision
  asserts that the locator's revision covers the whole text or the whole file as extracted — DICE
  cannot derive that from an untyped `sourceId` or from `additionalGrounding`, and the KDoc says
  so. The request refuses a revision with no locator, or one naming a different source key, while
  it is being built, so a mismatched pair never reaches an entry point at all. `SourceAnalysisRequestEvent` gains `sourceLocator()` and `sourceRevision()`, both open and both
  returning null, and `ConversationAnalysisRequestEvent` gains a constructor that takes a locator and
  an optional revision; the listener feeds both into the same `buildContext` call the direct entry
  points use, so the async path grounds propositions identically and a test captures the context the
  pipeline was handed to prove it. On REST, `POST /extract` takes optional `sourceLocator`
  (`{kind, value, connectorId?, display?}`) and `sourceRevision` fields and `POST /extract/file`
  takes the same two as multipart parts. Combinations that would quietly mean something else are
  rejected with 400 before the pipeline runs and before Tika reads an upload: a revision with no
  locator, an unknown `kind`, a `connectorId` on a `uri`/`file`/`content` locator, a `connector`
  locator without one, and a blank `value`. A colon inside a `connectorId` is accepted, because
  `ConnectorRef` escapes its own connector id when it renders a key: `gmail:eu-west` and `gmail`
  stay distinguishable, and a region-qualified connector id round-trips through `key()` unharmed.
  The same 400 also covers a source key or a source revision longer than the `SourceIdentityBounds`
  ceilings (2048 and 1024), both measured while the request is being read, so an over-long value is
  answered at the edge where a caller can act on it. Every one of these refusals now returns a body
  saying why, a new `ExtractErrorResponse`; the compatibility note below states what that changes for
  a caller.
  A revisioned request also derives each chunk's id from the source key, the revision, the
  chunk's ordinal, and its text, so re-posting the same revision lands on the same grounding rows
  instead of accumulating a fresh set per replay, while a different revision of the same source stays
  separately traceable. Those ids are context-scoped: the context id is part of the hashed identity,
  because a chunk id is what grounding is looked up by and `findByGrounding` is not context-scoped, so
  without it two contexts ingesting one document at one revision would mint one id and a grounding
  lookup in either could reach the other's propositions. They also assume a stable chunker: the chunk
  text and ordinal are in the identity, so re-posting one revision after a chunker configuration
  change re-mints the ids and grounds onto fresh rows beside the old ones. `POST /extract` answers
  with the propositions the store holds once the writes have run. `save` is the authority on what is
  there: exact-text dedup hands back an existing canonical row under its own id, and a merge or a
  reinforcement writes the revised proposition while the freshly extracted one is never stored at
  all. Both cases used to leave the response naming an id no read could resolve. Every proposition
  id in an extract response now resolves through `findById`, and a test asserts exactly that over the
  dedup, merge, contradiction and reinforcement paths.
  `ProvenanceEntryDto` gains `sourceRevision`, and the discovery `/why`
  response grows a `provenance` array of primitive-only `DiscoveryProvenanceDto` values built from
  the lineage's own entries and sorted by evidence key. The sort is what makes the field
  deterministic: provenance is read as raw Cypher over `DERIVED_FROM` edges and comes back in planner
  order, so without it one proposition could serialize its evidence differently from one read to the
  next. A pinned client jar compiled against `main` before any of this
  landed now runs as a test, so the compatibility boundary below is measured rather than asserted.
  Design note: [docs/design/source-revisions.md](docs/design/source-revisions.md).
  **Compatibility: additive, with the same scoped ABI boundary as the earlier slices.** Source, JSON,
  and Java constructor-descriptor compatibility are claimed. `@JvmOverloads` on `SourceAnalysisContext`
  preserves every concrete Java constructor descriptor and adds one on the end, and the same holds for
  `ExtractRequest`, `ProvenanceEntryDto`, and `LineageDto`; `rememberText` and `rememberFile` keep
  every descriptor they had, and each gains exactly one more, taking an `ExtractionRequest`. Full Kotlin synthetic constructor and `copy` ABI is **not** claimed for
  `SourceAnalysisContext`: adding a field to a data class changes `copy`/`componentN` and the
  synthetic `$default` constructor, so Kotlin code compiled against an earlier jar must be recompiled
  rather than swapped in. `SourceRevisionBinaryCompatibilityTest` runs the pinned legacy client and
  asserts exactly that split — both concrete constructors link, both `copy` descriptors raise
  `NoSuchMethodError` — with a negative control that removes the approved constructor and checks the
  same call site then fails. Five behavioural notes for hosts. **`POST /extract` answers with
  canonical stored ids.** This is a behavioural fix to the response content: the propositions the
  response names are the ones the store ended up with, so a merged or deduplicated extraction reports
  the canonical row's id where it used to report a pre-save extraction id that no read could resolve.
  The wire shape is unchanged — same fields, same types, same arity — and an extraction that creates
  fresh propositions answers exactly as it did.
  **The 400 responses of the extraction endpoints now carry a body.** `POST /extract` and
  `POST /extract/file` are endpoints that existed before this slice, and every 400 either of them
  returned had an empty body: a caller got the status code and no explanation with it. Every
  rejection raised by the new source-provenance validation now answers 400 with
  `application/json` holding a single string field — `{"error": "sourceRevision requires
  sourceLocator"}`, the new `ExtractErrorResponse`. That covers all six of those refusals on both
  endpoints: a revision with no locator, an unknown locator `kind`, a `connectorId` on a
  `uri`/`file`/`content` locator, a `connector` locator missing its `connectorId`, a blank locator
  `value`, and a source key or revision over the `SourceIdentityBounds` ceilings. The text is the
  wording of the check that refused, so a length rejection names the limit it broke and the length
  that broke it. Two older refusals keep the empty body they always had: blank `text` on
  `POST /extract`, and unparseable `sourceLocator` JSON on `POST /extract/file`. Who this affects:
  any client that reads the 400 responses of these two endpoints. A client that expected an empty
  body now receives JSON, and a client that deserializes 400 bodies has to accept the `error` field.
  A client that reads only the status code is unaffected, and no 2xx response shape moves.
  The `/why` response gains a
  `provenance` field, so a consumer that rejects unknown JSON properties needs to allow it; existing
  fields are unchanged, and the post-Wave-A shape is the baseline any later byte-for-byte `/why`
  promise re-bases onto. A revisioned REST request produces different chunk ids from the same request
  without a revision, so grounding rows written by the two are distinct; requests carrying no
  revision keep the ids they always had. And the async event path now reads `sourceLocator()` and
  `sourceRevision()` off the event, so a subclass that overrides them changes the provenance stamped
  on its propositions — subclasses that do not override are unaffected, since both default to null.
  No stored data migrates: `sourceRevision` stays absent from the JSON of a revisionless entry, which
  is byte-identical to what was written before.

- **EXPERIMENTAL.** One request object for the extraction entry points, carrying source provenance
  and versioned extraction content profiles (DICE #66). `ExtractionRequest` holds what a caller
  wants to say about one extraction on top of the text and the user it belongs to: the source it
  was read from, the revision of that source, and the content profile it runs under.
  `rememberText` and `rememberFile` each gain exactly one overload taking it —
  `rememberText(text, sourceId, user, additionalGrounding, perspective, mintNewEntities, request)`
  and `rememberFile(inputStream, filename, user, request)` — and the signatures those two methods
  already had are untouched, so every call and every override written against them keeps working.
  The next dimension extraction learns about arrives as a field on the request while the
  entry-point signatures stay where they are, so a host that overrides one keeps compiling and
  sees the new value without touching its override. A request checks its own coupling as it is
  built: a `sourceRevision` requires a `sourceLocator` whose key it matches, because a revision
  names a version of one specific source. A mismatched pair is refused there, before any entry
  point is called, so a caller can never reach extraction holding one. A profile is checked
  against nothing, because it is independent of where the material came from.
  `ExtractionRequest.NONE` is the empty request; a file call carrying it dispatches exactly as the
  three-argument call it resembles, so a subclass overriding only the six-argument `rememberText`
  still intercepts file ingestion the way it always did. Unintercepted, every call ends at the
  request-taking text method, so a host that wants one place to see all traffic overrides that
  one. `ExtractionContentProfileRef(name, version)` names a version of a host's
  content profile — the host's durable answer to what extraction of this kind of material should
  do. DICE carries the two strings and nothing else: it never looks a profile up, never reads
  policy out of it, and **selects no provider, model, or credential from it**. The host owns the
  catalog, authorizes the reference, and binds it to whatever it means. Identity is name and
  version together, so republishing a profile under a new version yields a reference the host can
  tell apart from the old one. The type validates non-blank components
  and caps their lengths (256 for a name, 64 for a version), because a reference is an identifier
  the host mints and no place to put a payload. It is not an authorization token, and may not
  carry a direct identifier or a dereferenceable secret. `SourceAnalysisContext` gains an optional
  `profile`, defaulting to null, with a `withProfile` copy helper. It is checked against no other
  field: a `sourceRevision` is coupled to its `sourceLocator` because it names a version of a
  specific source, while a profile is independent of everything else, and the `init` block says so
  without inventing a relationship the contract does not have. The request is the single door onto
  that field from the entry points, so nothing has to keep two copies of a profile in step. Adding
  the request argument by growing the existing declarations would have broken subclasses:
  `@JvmOverloads` emits every reduced-arity overload as `final` even on an `open` function, so
  folding it into `rememberText` would have turned the six-argument form into a final bridge and
  stopped a subclass overriding it from compiling. Each entry point is therefore two declarations,
  the one that was already there and the one taking a request.
  `SourceAnalysisRequestEvent` gains `profile()`, open and null-defaulted,
  and `ConversationAnalysisRequestEvent` takes it on its longer constructor. Both paths feed one
  `buildContext`, which is what makes the async path carry a profile identically; a test counts
  the accessor being read exactly once. Nothing downstream consults the reference — a test
  compares the whole context built with a profile against the one built without and asserts they
  differ in exactly that field. Profile, perspective, schema and tenant stay four independent
  dimensions: perspective describes conversational input, a profile is content policy, and a
  64-cell matrix test asserts every combination is constructible, that every ordered pair of
  dimensions realises its whole cross product, and that varying one leaves the other three
  identical. Design note:
  [docs/design/extraction-profiles.md](docs/design/extraction-profiles.md).
  **Compatibility: additive, with the same scoped ABI boundary as the Wave A slices.** Source and
  Java constructor-descriptor compatibility are claimed. `@JvmOverloads` on `SourceAnalysisContext`
  preserves every published constructor descriptor and adds one on the end; a test enumerates
  arities 3 through 12 (each with the trailing `DefaultConstructorMarker` Kotlin emits because
  `contextId` is a value class) and asserts all of them resolve. Every `rememberText` and
  `rememberFile` descriptor survives, with exactly one added per method name, on the end; a test
  pins the exact descriptor set of both names, asserts the request is always the last parameter,
  and asserts no entry point takes a locator, a revision or a profile as a loose argument.
  **Subclass-override compatibility is part of the claimed surface**: every signature that was
  overridable before this slice still is — `rememberText` at six arguments and `rememberFile` at
  three — and each method's request-taking form is overridable too. It is proven twice: a
  reflection test asserts `Modifier.isFinal` is false on all four and true on the reduced arities
  that were already final bridges, and a Java subclass in the compat suite overrides both
  signatures, so the suite compiling is the second proof (`javac` rejects `@Override` on a final
  method). A Kotlin pin calls every shape a caller could have written against those two signatures
  — every published arity, positional and named — from a subclass that overrides both, and asserts
  each call reaches the override. Being overridable is not the whole guarantee — the override also
  has to be reached — so two further tests pin the dispatch rule: a subclass overriding only the
  text entry points still sees file ingestion, and a file call carrying a request goes to the
  request-taking text method.
  `ConversationAnalysisRequestEvent` keeps its five-argument constructor and gains a
  six-argument form; its `sourceLocator` parameter relaxes from non-null to nullable, so a
  publisher can name a profile for material it has no typed source for, and every call that
  compiled before still compiles. Full Kotlin synthetic `copy` and `componentN` ABI is **not**
  claimed for `SourceAnalysisContext`: an added field rewrites `copy`, adds a `componentN` method,
  and changes the synthetic `$default` constructor, so Kotlin code compiled against an earlier jar
  must be recompiled rather than swapped in — the same half of the boundary #64 declined, pinned
  here by a test asserting exactly one `copy` remains and that it takes twelve arguments. No
  stored data changes and no migration is required: nothing serializes a profile yet, and no
  extractor DICE ships reads `context.profile` either. What exists is the means to build one: a
  host-supplied `PropositionExtractor` — the pluggable interface every consumer of
  `IncrementalPropositionExtraction` already wires in — receives the whole context on every
  `extract()` call, `profile` included, so a host can build a reader for its own content-policy
  identity today. DICE carries the profile to the extractor and stops there: every extractor DICE
  ships is behaviour-identical with or without one, and a host extractor that chooses to read
  `context.profile` is free to act on it however it defines. `ExtractionContentProfileRef` carries
  `@ApiStatus.Experimental` and its shape may still move. A Kotlin `@RequiresOptIn` marker would
  make that enforceable at the call site rather than advisory; DICE defines none today and the
  design note records it as an open question.

  **A run reference travelled with this slice for one round, was pulled back out, and has now
  returned on the request** (PR #94 review, then PR #95). `ExtractionRunRef` first shipped
  identity-only, as a loose parameter on every `remember*` entry point, ahead of the durable run
  store that would key on it. Nothing consumed it: `persistAndProject`, the method that actually
  saves extraction's output, takes only the pipeline's result and never sees the context that
  would have carried a run reference, so a caller passing one got it silently accepted and then
  dropped. The review's objection was to the parameters, so the parameters went, and
  `ExtractionRequest` arrived to make the next dimension cost no signature at all. `currentRun` is
  now a fourth field on that request, reaching `SourceAnalysisContext`, `SourceAnalysisRequestEvent`
  and `ConversationAnalysisRequestEvent` the way a profile does — and the entry-point descriptor
  sets are byte-for-byte the ones the paragraph above describes. That is the request object paying
  for itself: a new extraction dimension landed with no new method, no new arity, and nothing for a
  subclass or a Java caller to migrate. What has not changed is that nothing reads the run yet. It
  is identity only until the durable run store lands (DICE #67 and the run-model slices above it);
  a test pins that `persistAndProject` still has exactly one overload taking only the pipeline's
  result, so there is still no write for a run reference to reach.

  Full Kotlin synthetic `copy` and `componentN` ABI is **not** claimed for `SourceAnalysisContext`:
  two more fields rewrite `copy`, add two `componentN` methods, and change the synthetic `$default`
  constructor, so Kotlin code compiled against an earlier jar must be recompiled rather than
  swapped in — the same half of the boundary #64 declined, pinned here by a test asserting exactly
  one `copy` remains and that it takes thirteen arguments. No stored data changes and no migration
  is required: nothing serializes a profile or a run reference yet. Extraction, resolution, and
  revision ordering are behaviour-identical; a profile changes what a run is attributed to, not
  what it does. `ExtractionContentProfileRef` and `ExtractionRunRef` both carry
  `@ApiStatus.Experimental` and their shapes may still move while #67 lands. A Kotlin
  `@RequiresOptIn` marker would make that enforceable at the call site rather than advisory; DICE
  defines none today and the design note records it as an open question.

- **EXPERIMENTAL.** The extraction run model in `dice` core — the value types DICE #67's store,
  lineage and wiring slices build on. `ExtractionRun`, keyed by (`ContextId`, `ExtractionRunRef`)
  through the new `ExtractionRunKey`, records the profile version in force, the ordered source
  revisions it read, its lineage, prompt/schema/metamodel fingerprints (the metamodel one is written
  by the extraction coordinator in a later slice, which resolves the declared schema stamp from the
  host's `DeclaredSchemaSource` and hashes it; per-proposition schema attribution is answered by
  following a proposition back to its run through run lineage), extractor/host/runtime
  identity, requested model configuration, pseudonymous subject references, experiment and cohort
  labels, status, timing, counts, invocation records, bounded failures in a closed vocabulary, and
  an explicit
  replay-fidelity value. Nothing stores one yet: the lifecycle state machine and the store contract
  are the next slice, and no code constructs a run during extraction until the wiring slice.
  **Requested and observed model facts are separate types, structurally.**
  `ExtractionRequestedModelConfig` sits on the run header and holds what the host asked for —
  portable fields only: model and role, temperature, top-p, top-k, max tokens, presence and
  frequency penalties, thinking and selection fingerprints, and a timeout. There is no provider
  extension object, no settings blob and no free map, because that is where credentials, system
  prompts and whole SDK request bodies get persisted by accident; a provider-specific knob folds
  into one of the opaque fingerprints. What actually happened is an `ExtractionInvocationRecord`
  per attempt, carrying the configured service, `ExtractionModelUsage`,
  `ExtractionProviderResponseFacts`, timing and outcome. An invocation record has no field of the
  requested type and the two share no property name — `requestedModel` versus `responseModel` — and
  both are asserted by test, so nothing can present a setting as an observation. An absent observed
  field stays absent: a run that asked for a model and got no model name back records null rather
  than echoing the request. Ranges are validated where providers agree and left open where they do
  not, so a temperature of 2.0 is accepted. **Invocation identity comes from the call plan.**
  `ExtractionInvocationId` is (`invocationIndex`, `attempt`): the index is the call's ordinal in the
  run's plan, allocated by `ExtractionInvocationRecord.plan(n)` before any request goes out, and the
  attempt counts retries of that same call from 1. Completion order writes into identities that
  already exist — there is no factory taking a position in a result list, `retry()` carries the
  index forward and resets every observed field, `invocationsInPlanOrder()` reads the plan back out
  of records stored in arrival order, and a run rejects two records sharing an identity. That makes
  (`runId`, index, attempt) a deterministic child key for the store slices. **The root run
  reference is denormalized.** `ExtractionRunLineage` carries the run, its parent, what it
  supersedes, its pass index, and its root, following OpenLineage's `ParentRunFacet`, which also
  ships a root alongside the immediate parent so consumers need not walk the chain. The root is
  fixed at mint — a parentless run is its own root, a child takes its parent's root. `root()` and
  `childOf()` (`copy()` follows too, via `@ConsistentCopyVisibility`) are the only public way to
  mint one: `root()` sets the root to the run's own ref, `childOf()` derives it from the actual
  parent lineage it is handed, and either way no public parameter can carry a root that disagrees
  with the parent chain. That closes the public API only. Kotlin reflection, and a Jackson
  deserializer resolving the primary constructor the same way, can still construct one with a
  contradictory root — `ExtractionRunLineageTest` pins the gap openly. Nothing serializes this type
  today, so it affects a future store slice, not current wiring. Self-parenting and
  self-supersession are still rejected in the `init` block. Cycles longer than one need the other
  runs and stay with the store that walks the chains. **Privacy is
  a contract with an enforced floor.**
  `ExtractionActorRef`, `ExtractionRequestRef`, `ExtractionSessionRef`,
  `ExtractionPersonalizationRef`, `ExtractionDeploymentRef`, `ExtractionExperimentRef` and
  `ExtractionCohortRef` are all `ExtractionOpaqueRef`: host-minted tokens DICE compares and never
  parses, bounded to 256 characters and restricted to `A-Z a-z 0-9 . _ : ~ -`, which rejects an
  email address, a URL, a file path, a JSON fragment and a human name outright. The KDoc states what
  that does not prove — a value type cannot tell a pseudonym from a username — rather than implying
  a guarantee. A token's `toString` shows eight characters and a validation message never quotes the
  value it rejected. **Free text cannot reach durable storage through `ExtractionFailure`.** The
  record speaks a closed vocabulary and has no `String` parameter, property or field, and no factory
  taking a `Throwable`: a classified `ExtractionFailureCode` (11 values), an optional
  `ExtractionFailureStage` (10 values) saying where in the run's work it happened, an optional
  provider status bounded to 100..599, and an optional `ExtractionFailureMeasure` pairing one number
  with an `ExtractionFailureQuantity` that names its unit — `TOKEN_COUNT`, `ELAPSED_MILLIS`,
  `RETRY_AFTER_SECONDS` — so 4096 can never be recorded without saying it is tokens. The earlier
  shape, a code plus a bounded whitespace-flattened `detail` string, closed nothing a #95 review
  comment cared about: a truncated prompt is still a prompt, and a credential, an email address or a
  paragraph of protected text all fit in 512 characters. The vocabulary closes it at construction,
  which is why `detail`, `of(code, detail, ...)`, `fromThrowable` and `MAX_FAILURE_DETAIL_LENGTH` are
  all gone. "Chunk 3 of 12 exceeded the token budget" survives as `invocation.invocationIndex` plus a
  `TOKEN_COUNT` measure; the sentence, the part nobody could vouch for, does not. A host that wants
  the exception message keeps it under its own retention and access rules. Canary tests take raw
  source text, a prompt fragment, an email address and two credential shapes a scanner recognises,
  and assert no constructor, factory or method will take any of them, that no type a failure reaches
  has a text field, and that every value a fully populated failure holds is an enum, a number or an
  instant. Tests still extract from a fixture whose source text is known and assert no fragment of
  it, no address shape, no link shape and no long digit run survives into a field-by-field dump of a
  fully populated run.
  **`ProtectedContentRef` ships as specification only.** One interface, two members — an opaque
  `handle` and an `expiresAt` — and no implementation, no production reference, and nothing DICE
  stores. It is the written contract for a host keeping detailed failure material of its own, and it
  hands the host all three jobs: the writer, because DICE never sees the material; the reader,
  because resolving a handle runs under the host's access rules and the handle grants no access on
  its own; and retention, where `expiresAt` is the host's declaration and the host's own job is what
  makes it true. The KDoc carries a worked example of a host writing an exception message into its
  vault under a handle for ninety days. A type of this name shipped in an earlier #98 draft as a
  stored value and was deleted during review, because nothing attached it to a run and DICE had no
  writer, reader or retention behaviour behind it; a test now asserts the interface is abstract and
  that no compiled DICE class mentions the type. **Replay fidelity never claims exact replay.**
  `ExtractionReplayFidelity` is `NONE`, `METADATA`, `APPROXIMATE`; the strongest value is still
  approximate and `strongest()` returns it so appending a value cannot quietly strengthen the claim.
  **`ExtractionRunStatus` ships the four values only** — `RUNNING`, `COMPLETED`, `FAILED`,
  `CANCELLED` — with no transition rules, which belong to the store contract. `COMPLETED`'s meaning
  is stated on the value: every product the run's request called for is durably persisted or
  terminally disposed, written after persistence, so a run whose persistence never finished stays
  `RUNNING`. The two MLflow states DICE does not have are deliberate: `SCHEDULED` has no writer
  without a scheduler, and an externally killed run is `CANCELLED`, because stopping short of its
  products is the same fact whichever side pressed stop. OpenTelemetry's GenAI attribute names are
  not adopted: every `gen_ai.*` attribute is still at Development stability and the conventions
  moved to a separate repository in June 2026, so pinning a stored schema to them buys interop now
  and a migration later. **One cap rule**: every bound is a named constant on `ExtractionRunLimits`,
  checked in the `init` block of the type that owns the value, and an over-long value is rejected
  rather than truncated, because a shortened identifier is a different identifier. Identifiers cap
  at 256 characters, a provider status falls in 100..599, and the three collections cap at 256
  source revisions, 1024 invocation records and 64 failures. The rule now has no exception, because
  the model has no free-text field for one to apply to. `sourceKey` and `sourceRevision` carry no length bound on `ExtractionRun`: their one
  bound lives on `SourceRevisionRef`, the type that owns those strings, which checks both halves
  against `SourceIdentityBounds` at construction (`docs/design/source-revisions.md`). A run accepts
  whatever that type accepts and adds no cap of its own, so a revision a query worked with can
  never fail on the way into run recording.
  One further string sits outside the rule too: `ContextId.value` — `ContextId` is a DICE-wide type owned by the
  agent framework — which matters because the tenant is half of `ExtractionRunKey`, so the store
  key is bounded on one side only. Two bounds are enforced away from the field they protect:
  `plan(count)` checks the invocation limit against the count before allocating anything, so a
  chunk-derived plan size cannot exhaust memory on its way to being rejected, and a run rejects a
  failure whose `invocation` names an identity it holds no record of, because a dangling reference
  reads as evidence about a call that nothing can join it to. A failure outside any model call
  names no invocation and is always accepted. Timing on an invocation record is an observation and
  may be absent on a terminal outcome: a `SUCCEEDED` attempt with no `startedAt` means the clock
  was not recorded, and requiring one would push callers to invent a duration. Design note:
  [docs/design/extraction-runs.md](docs/design/extraction-runs.md).
  **Compatibility: additive, new types only.** Nothing existing changes. No existing class gains or
  loses a member, no signature moves, no default changes, and no behaviour differs — this slice adds
  types to `com.embabel.dice.proposition.extraction` and touches nothing that was already there.
  `ExtractionFailure`'s reshape is inside this slice: the type is new here, so nothing released has
  ever seen the `detail` field.
  Source, binary and Java compatibility are therefore all unaffected, and the scoped Kotlin ABI
  boundary the Wave A and B slices declared does not apply because no existing data class gained a
  field. No stored data changes and no migration is required: nothing serializes a run yet, and the
  first thing that will is the store slice. `ExtractionRun` is a plain class rather than a data
  class, so it publishes no `copy` or `componentN` to be compatible with later — deliberate, since a
  data class cannot defensively copy its collection parameters and a seventeen-field generated
  surface would pin an ABI while #67 is still moving; equality and hash are hand-written and a test
  varies each of the seventeen components in turn. Every type carries `@ApiStatus.Experimental`,
  asserted by a test that reads the class files because the annotation has class retention, and the
  shapes may still move while the remaining #67 slices land. The `@RequiresOptIn` question #66
  raised is unchanged and still open.

- `ExtractionRequestedModelConfig` now implements the framework's `LlmHyperparameters` (PR #95
  review), so the six hyperparameters it already carried read back as the interface a host that
  built an `LlmOptions` already knows, not as a lookalike copy. `from(options, modelRole,
  thinkingFingerprint, selectionFingerprint)` builds one straight off an `LlmOptions`, taking
  `modelRole` from `options.role` by default. **Compatibility: additive.** The data class's
  constructor descriptor is unchanged; the six fields keep their names and types and just gain
  `override`, and the new supertype adds no field.

- `ExtractionModelUsage` gains a companion factory, `from(usage: com.embabel.agent.core.Usage)`
  (PR #95 review), mapping `promptTokens` to `inputTokens`, `completionTokens` to `outputTokens`
  and `totalTokens` straight across, and leaving `cachedInputTokens` and `reasoningTokens` null
  because core `Usage` does not report them. The record stays its own type: `Usage` is final and
  carries the native SDK object this record deliberately does not store. **Compatibility:
  additive.** One new factory method, nothing existing changes.

- **EXPERIMENTAL.** The extraction run lifecycle and store contract in `dice` core, plus the
  in-memory reference implementation — the state machine DICE #67's Drivine store and coordinator
  build on. A run starts `RUNNING` and ends `COMPLETED`, `FAILED` or `CANCELLED`; there are no other
  edges, a terminal run never re-opens, and it never moves from one terminal state to another.
  **`ExtractionRunStore` splits its writes along that line.** `save` records a running run and
  rejects any other status, so a terminal status cannot enter through the door that also accepts new
  keys — and rejects a running run carrying a `finishedAt`, since `ExtractionRun` leaves
  status-and-timing pairing to the state machine and a record that reads as running and as finished
  at once makes every page meeting it guess which. `transition` is the only writer of a terminal
  status and is compare-and-set. That makes
  `COMPLETED`'s rule enforceable rather than advisory: it asserts every product the run's request
  called for is durably persisted or terminally disposed, so it is written only after persistence —
  by the coordinator once `persistAndProject` returns on the legacy path, and inside the commit
  transaction on the #68 path. A run whose persistence never finished stays `RUNNING` and retryable,
  a partial-success commit leaves it `RUNNING` so a terminal run never has re-committable products
  behind it, and a run with zero products completes vacuously. **A transition derives the terminal
  run; `ExtractionRun` gains no mutators.** `ExtractionRunTransition` carries the terminal status,
  the finish instant and optionally the final counts and failures, and its `applyTo` is the only
  place a terminal run is derived. `counts` and
  `failures` are nullable and follow one rule — null keeps what the run recorded, a value replaces
  it — and an empty failure list is a value. A `FAILED` transition need not carry a failure and a
  `COMPLETED` one may, because a run that retried past a failed attempt and finished still happened.
  **Idempotency is insert-or-compare on a canonical payload fingerprint, never `MERGE … SET`
  overwrite.** A store records the fingerprint of the write that ended a run; a repeat with the same
  fingerprint replays as success and changes nothing, a repeat with a different one throws
  `ExtractionRunConflictException`, and a `save` against a terminal run is rejected outright.
  Overwriting is safe for a record still being written and wrong for one that is finished, because it
  lets a late or duplicated writer silently rewrite how a run ended. The fingerprint covers the
  terminal write and not the run, so a coordinator that recorded another attempt between a terminal
  write it never saw the answer to and its retry still replays. `ExtractionRunFingerprint` specifies
  the encoding rather than leaving it to a serializer: the length-prefixed, count-prefixed, sorted
  SHA-256 convention `MetamodelVersion.contentHash` already uses, chosen against the three RFC 8785
  failure modes — key order, number rendering and insignificant text — with instants rendered fixed
  width, absent distinguished from empty, a version tag on the input, and a golden-literal test
  pinning the digest of a fixed payload because it is a persisted format. Two mechanisms from the
  idempotency prior art are deliberately not adopted: no epoch or writer generation of the Kafka
  kind, since epochs fence zombie writers across systems and the compare-and-set inside one store
  transaction already decides two writers racing on one row; and no key expiry of the Stripe kind,
  since a run header is a permanent audit row and a 24-hour prune would delete the evidence rather
  than the bookkeeping. **Every read is tenant-scoped and bounded.** `findRun` and `invocationsOf`
  take a key; `runsInContext`, `childrenOf` and `runsOfRoot` take a positive limit, the first and
  last also an optional `since` window; `ancestorsOf` walks the parent chain bounded and cycle-safe.
  Scope is pushed into the query and applied before the limit — a page that limited first would drop
  a tenant's runs behind a busier neighbour's and report the shortfall as an empty tenant — which is
  why none of the scoped reads has a default body. The `ContextId`-typed overloads do have default
  bodies and only forward to the `String`-typed override point, which exists because `ContextId` is
  a Kotlin value class whose methods get mangled JVM names; `ExtractionRunKey` gains a matching
  `of(contextIdValue, runId)` factory for the same reason. Pages come back newest first by start
  time, tie-broken by run id, so a page is repeatable when two runs share an instant. Every lookup,
  page, chain walk and aggregate fails closed across tenants, and the chain walk stops rather than
  crossing: a parent that resolves only in another tenant is treated as unresolved. `runsOfRoot` is
  the read the denormalized root reference exists for — a whole lineage in one indexed read.
  **A save never deletes an invocation record, and neither write puts a terminal one back to
  outstanding.** Invocation records live as child rows with their own lifecycle, so a caller updating counts
  from a run it loaded before an attempt was recorded keeps that attempt. `save` and
  `recordInvocation` share one merge rule for the records they carry, and that merge preserves the
  stored list's own order: an existing id is always replaced at its stored position, and only a
  genuinely new id is appended, because `ExtractionRun.equals` compares this list by position and a
  reordering replay would read as a change it is not. While an id's stored record is `IN_FLIGHT`, an
  incoming record for it updates in place; once the stored record is terminal it is locked, and an
  incoming record for it is accepted only when it equals the stored one exactly (a no-op replay) —
  every other write for that id is rejected with `ExtractionRunConflictException`, whether it claims
  a different outcome or the same outcome with different timing, usage or provider facts. That
  closes a delayed `IN_FLIGHT` write racing behind the terminal one, which would otherwise put a
  succeeded or failed attempt back to outstanding, and closes the narrower case of a delayed write
  that repeats the correct outcome and omits the facts the terminal write actually carried — either
  way the record of how the attempt ended survives. Two residuals remain open and are documented
  here, because an `IN_FLIGHT` record is last-writer-wins, whole-record, until it turns terminal: a save
  that carries an old, non-empty invocation snapshot can overwrite dispatch details a
  `recordInvocation` call filled in since that snapshot was read, and two `recordInvocation` calls
  racing on the same still-`IN_FLIGHT` id can just as easily overwrite each other's disjoint
  dispatch facts: the in-place update replaces the whole record wholesale and never merges fields
  from the one it displaces. A save that carries an empty invocation list, the default, leaves every
  stored record untouched, and that is the pattern the `save` KDoc now recommends for a caller updating the header
  alone; the `recordInvocation` KDoc states its own half of the residual directly, since no
  caller-side pattern avoids two writers genuinely racing on one attempt's dispatch facts.
  **`ExtractionRun` gains a `version` field, and a header save is compare-and-set on it.** Two
  callers can hold a run at once — one updating counts, one recording a source revision it just read
  — and whichever saves second must not silently put the header back the way it looked before the
  first save. `save` accepts a write only when it names the version currently stored and rejects it
  with `ExtractionRunConflictException` otherwise, naming both versions so the caller can read the
  run again and rebuild its update; a save whose content is already exactly what is stored replays
  as a no-op regardless of the version it names, so a retry that never learned its first attempt
  landed is never told it conflicted. The version names the CAS generation the header is currently
  at: a run that has never been saved, and the run its first accepted save produces, both carry `0`,
  since that first save inserts the row and there is no earlier
  generation for it to raise past; a first save naming any other value is rejected; each later save
  that actually changes the header raises it by one, while a no-op replay is accepted too and leaves
  it where it stood; `recordInvocation` never moves it because an invocation write is not a header
  write; and a terminal write carries it across unchanged because a terminal run takes no more
  saves. An
  earlier version of this change tried a field-by-field merge, letting each save keep whatever the
  other did not touch, and a review round found it could not be made correct: two writers'
  independent count contributions cannot be recovered by keeping the larger number, since either may
  have counted disjoint work the other could not see; a union of source revisions can reverse the
  order they were read in, which is the field's own documented meaning; and combining fields from
  two different saves can produce a header no writer ever actually held. Compare-and-set never
  combines two writers' data — an accepted save replaces the whole header at once, and a stale one
  is rejected and left for the caller to retry with its own new work added on top of what is now
  stored, which is where the domain knowledge to combine them correctly lives.
  **`InMemoryExtractionRunStore` ships in main sources**, following the convention
  `InMemoryCollectorTraceStore` set, and its compare-and-set is real: every write and read runs
  inside one monitor, so a status read and the write that changes it cannot interleave. It publishes
  no unscoped read anywhere, test helpers included, because one instance holds every tenant's runs. A
  durable backend gets atomicity from its own transaction, and it has to encode the version compare
  and the once-terminal-stays-terminal check itself, the way this store's `synchronized` block
  encodes them for the in-memory case — a conditional `WHERE`/`MATCH` on the stored version, and one
  on the stored outcome. That conditional check has to sit behind a content-equality check: a
  byte-identical resend has to succeed as a no-op at any version it names, so a
  backend answers success without writing anything when every field already matches what is stored,
  and only reaches the version-gated write when something genuinely differs. `ExtractionRunConflictException`'s
  class doc now names all five rejection cases the mechanism produces: an incompatible terminal
  rewrite, a write against an already-ended run through either `save` or `recordInvocation`, a save
  disagreeing with the stored lineage or start time (tenant is half of the key, so it cannot
  disagree without addressing a different run entirely), a save naming a stale header version, and
  an invocation write, through either door, that differs from an attempt already terminal.
  `AbstractExtractionRunStoreContractTest` in `dice-storage` is the cross-backend suite the Drivine
  store will inherit, mirroring `AbstractMetamodelVersionStoreContractTest`'s arrangement; the cases
  a durable backend is most likely to diverge on are pinned here, in the cross-backend suite, and
  mirrored in a `dice`-local test — replay after an interleaved invocation record (which a backend re-deriving the fingerprint from the
  stored run fails), lineage and start-time save rejection separately, kept-versus-replaced counts,
  the full terminal-to-terminal matrix, child-row survival, a first save rejecting a nonzero
  version, a stale header save rejected outright, an accepted save replacing the whole header, a
  byte-identical resend replaying as a no-op at a stale version and at a reordered invocation list,
  the terminal lock exercised through `save` and through `recordInvocation` for every conflict
  shape it produces, the version check exercised through `save`, the only door a header write can
  reach it through, and three concurrent races — `save`
  against `save`, `recordInvocation` against `recordInvocation`, and `save` against
  `recordInvocation` — each asserting exactly one write lands. Design note:
  [docs/design/extraction-runs.md](docs/design/extraction-runs.md).
  **Compatibility: source-additive; two Kotlin default-argument entry points need a recompile.** No
  existing class loses a member and no signature moves. `ExtractionRun` gains an eighteenth
  constructor parameter, `version: Long = 0`, appended after `failures`; the companion `of()`
  factory gains the same parameter in the same position. Every existing call site, Kotlin or Java,
  keeps compiling unchanged — a source compatibility guarantee. Binary compatibility is narrower,
  confirmed by comparing `javap` on the compiled class and its companion before and after this
  parameter landed. Before `version`, both the primary constructor and `of()` carried seventeen
  parameters, four required (the tenant, lineage, status and start time) and thirteen optional; both
  now carry eighteen, fourteen optional. Two synthetic bridges changed descriptor, one per entry
  point: the constructor's own bitmask-carrying synthetic constructor, and `of()`'s static
  `of$default` bridge, each growing by one `long`. Kotlin's own default-argument call syntax — a
  constructor call or an `of()` call omitting any one of the thirteen previously optional parameters,
  through either entry point — routes through one of these two bridges regardless of which parameter
  is omitted, so a class file already compiled against the previous `ExtractionRun`, using that
  calling convention through either door, throws `NoSuchMethodError` against this jar until it is
  recompiled — the same category of exposure `SourceRevisionBinaryCompatibilityTest` pins for other
  types in this module, though no equivalent test exists yet for `ExtractionRun`. Every other
  pre-existing call shape is unaffected: `@JvmOverloads` still publishes the previous
  seventeen-argument constructor and the previous seventeen-argument `of()` — every parameter through
  `failures`, naming none of the new one — as their own overloads, and both overloads' descriptors
  are untouched, so a Kotlin call giving all seventeen previous arguments explicitly to either entry
  point, or a Java call at any of the shorter `@JvmOverloads` arities on either, still links without
  recompiling. Nothing outside `dice` and `dice-storage` constructs an `ExtractionRun` today, so a
  recompiled dependent closes both gaps.
  A caller that saves a run once and never again sees no difference. A caller that saves the same run
  a second time, building the update without reading back what the first `save` returned, sees
  its default `version = 0` conflict with the `1` the store now holds — the same
  read-modify-save discipline `save`'s own KDoc already asks of a caller recovering from any other
  conflict. No real caller does this today: nothing outside a test calls `save` at all yet, so the
  migration this describes is the contract the wiring slice builds against; running code is
  unaffected. `ExtractionRunKey` gains a `companion object` with a `@JvmStatic of(String, String)`
  factory, which adds API and changes none: the data class
  keeps its generated constructor, `copy` and `componentN` unchanged, so source, binary and Java
  compatibility all hold. Everything else is new types in `com.embabel.dice.proposition.extraction`.
  No stored data changes and no migration is required: nothing persists a run outside the in-memory
  store yet, and the first thing that will is the Drivine slice. The fingerprint encoding is a
  persisted format from the moment a durable store records one, so it is pinned by a golden literal
  in this slice, ahead of the first row a durable store will ever write. Every new type carries
  `@ApiStatus.Experimental`, added
  to the same class-file assertion the run model uses, and the shapes may still move while the
  remaining #67 slices land.

- **EXPERIMENTAL, reworks the entry above.** Invocation records get their own write door and their
  own concurrency control, closing a lost-update window review found in the entry above's design:
  `save` no longer merges the invocation records it is handed into the ones already stored.
  `recordInvocation` is now the sole door onto invocation state, insert-or-compare on the record's
  own `(invocationIndex, attempt)` key. **What was wrong.** Versioning the header protects header
  fields; it did nothing for invocation rows folded in by identity, because `recordInvocation` never
  advanced the header's version. A header save built well before a later `recordInvocation` call
  landed could still name the version currently stored, be accepted as a genuine header change, and
  carry a stale invocation snapshot in on the same write — silently replacing `IN_FLIGHT` dispatch
  details, or a settled terminal outcome, that call had already recorded, with no conflict raised on
  either side. Two independent header writers, each merging an attempt recorded before the other's
  own read, could lose each other's facts the same way. That is the lost-update window the finding
  on PR #98 named: the header's compare-and-set generation cannot fence state that recording an
  attempt does not move it for. **What changed.** `save` now writes header fields only —
  `ExtractionRun.invocations` on the run it is handed plays no part in what it accepts, rejects, or
  replays as a no-op, and it cannot originate, update or remove an invocation row under any
  circumstance. Every invocation write goes through `recordInvocation`, which keeps its existing
  in-place-while-`IN_FLIGHT`, locked-once-terminal behavior, entirely off the header's generation:
  two attempts on different keys never contend with each other or with a concurrent header save. Run
  state here follows the model lineage systems such as OpenLineage use for a run's events —
  independent writers contribute rows, and no write rewrites a row another writer owns — the same
  shape the header's own compare-and-set already gave header fields in the entry above, now
  extended to invocation rows on their own key. **The contract test suite changed with it.** The cases in
  `AbstractExtractionRunStoreContractTest` that pinned a header save merging, updating or preserving
  invocation children through its own payload are gone, because they encoded the defect; new cases
  cover the corrected contract — a stale header save carrying an old invocation snapshot leaves a
  newer stored invocation intact, a header save embedding a brand-new, a changed, or an emptied
  invocation list never creates, updates or deletes a row, and two concurrent `recordInvocation`
  writers on different attempts both land. `ExtractionRunConflictException`'s class doc now names
  four rejection cases, down from five: a save can no longer raise the invocation-terminal-conflict
  case, since it no longer reads or writes that state. **Compatibility: behavioral, no signature
  change.** `ExtractionRunStore` and `InMemoryExtractionRunStore` keep every method signature; a
  caller that only ever updated the header through `save` and recorded attempts through
  `recordInvocation` sees no difference. A caller relying on the old, defective behavior — a header
  save silently carrying an invocation update in on the same write as a header change — stops seeing
  that update land through `save` and has to call `recordInvocation` directly instead; no shipped
  caller does this today, since nothing outside a test calls `save` with a non-empty invocation list
  yet. Design note: [docs/design/extraction-runs.md](docs/design/extraction-runs.md).

- **EXPERIMENTAL, reworks the two entries above.** The terminal fingerprint now covers the
  transition's identity alone, and a run that ends announces itself. **The digest narrowed, and
  `ExtractionRunFingerprint.TERMINAL_VERSION` moved from `xrun-terminal:v1` to `xrun-terminal:v2`
  with it.** `ofTerminal` takes the terminal status and the finish time; the counts and failures a
  transition carries no longer reach the hashed bytes, and `ofTerminal`'s two payload parameters are
  gone. Two writes that agree on status and finish time are the same terminal write, so the second
  replays whatever numbers it names, and the run keeps what the first accepted terminal write
  delivered — a run's outcome is written once. **Why.** Folding the outcome into the digest made
  every difference in the payload an incompatible rewrite, which reads as safe and buys an audit
  nothing: the first write had already landed and the second changed nothing either way, so the only
  thing the wider digest decided was whether the caller heard "conflict" or "replay". What it cost
  was the persisted format. The digest is stored beside a run and compared against every retry, and
  under `v1` it moved whenever the outcome payload gained a field — so DICE #69's typed product
  outcomes would have changed a format already written to disk. Under `v2` every field #69 adds
  lands in the counts-and-failures half, reaches none of the hashed bytes, and no recorded digest
  stops matching. Counts and failures still travel on the transition and still reach the terminal
  run: `null` keeps what the run recorded and a value replaces it, exactly as before. What changed
  is that the distinction decides the row a store writes, and the digest never sees it. **A run that ends emits a
  `DiceEvent`, exactly once.** `ExtractionRunTransitioned` carries the run in its terminal state and
  fires from the store for the call that ended it. A `REPLAYED` transition emits nothing, because a
  coordinator retrying a terminal write whose answer it never saw would otherwise notify every
  downstream consumer a second time for a run that ended once; a rejected write, a `save` and a
  `recordInvocation` emit nothing either. The listener reaches the store as a constructor
  collaborator defaulting to `DiceEventListener.DEV_NULL`, the shape
  `EventEmittingPropositionRepository` already uses — nothing is wired automatically, and a host
  with nothing listening constructs the store as it always did. The announcement is made after the
  write has landed and outside the store's own lock, so a listener that blocks or reads the run back
  holds up no other writer. **The contract suite carries both promises.** Its store factory now
  takes a `DiceEventListener`, since a suite that could not observe the announcement could not hold
  a backend to it, and the no-argument `store()` forwards to it with `DEV_NULL`. New cases: a retry
  carrying different counts and failures replays and the first write's outcome stands; keeping
  counts and replacing them are different claims on the run that lands, and the digest sees neither;
  one announcement per applied transition and none for a replay; every terminal status announces the
  run it ended; a rejected terminal write announces nothing; a `save` and a `recordInvocation`
  announce nothing; and eight threads racing to end one run produce one announcement between them.
  The cases that pinned counts and failures as part of the compared payload are gone, because the
  digest no longer covers them. **Compatibility: breaking for two callers, neither of which exists
  yet.** `ExtractionRunFingerprint.ofTerminal` loses its `counts` and `failures` parameters, so a
  caller passing them stops compiling; nothing outside `dice`'s own tests calls it. Every recorded
  `v1` digest becomes unmatchable, and nothing durable holds one — no store outside the in-memory
  reference has written a run — so no migration follows. `InMemoryExtractionRunStore` gains an
  optional first constructor parameter with `@JvmOverloads`, so its no-argument construction keeps
  working from Kotlin and Java alike. `ExtractionRunStore`'s interface is unchanged.
  `ExtractionRunTransitioned` is new and carries `@ApiStatus.Experimental` like every other type in
  this train, added to the same class-file assertion. Design note:
  [docs/design/extraction-runs.md](docs/design/extraction-runs.md).

- **PR #98 review round 2: the reference store now bounds itself.** Three findings from that
  review, closed in `InMemoryExtractionRunStore`. A host running the reference store in production
  is accepting all three: the store now forgets old runs, a busy tenant no longer changes how fast
  another tenant's page comes back, and a failing listener no longer looks like a failed transition.
  **The cap.** `InMemoryExtractionRunStore` kept every run and every terminal fingerprint forever.
  A new `maxRuns` constructor parameter, defaulting to 10,000 and added last so `@JvmOverloads`
  keeps the existing Java descriptors, evicts the oldest ended runs by `startedAt` once an insert
  would push the store over it. A run still `RUNNING` is never evicted; a store where every run
  happens to be running can grow past the cap, and that logs once at `warn`, not on every insert.
  **The tenant index.** `page()` filtered and sorted every tenant's runs while holding the monitor,
  so a scoped read cost was proportional to the whole store, not to the tenant asking. A per-tenant
  index of run keys, maintained on insert and eviction, means `runsInContext`, `childrenOf` and
  `runsOfRoot` now only ever look at their own tenant's runs; the rule that scope is applied before
  the limit is unchanged. **The listener.** `transition` let a throwing listener's exception reach
  the caller after the terminal write had already landed, so a caller retrying on that exception saw
  `REPLAYED` and no event for either attempt. The announcement is now wrapped in a catch that logs
  the failure at `error` with the run's key and still returns the result as applied.
  **Compatibility: additive.** All three land through a single new constructor parameter with a
  default; every existing call site, Kotlin or Java, keeps compiling and keeps its prior behavior
  short of the fixes themselves. Design note:
  [docs/design/extraction-runs.md](docs/design/extraction-runs.md).

- **EXPERIMENTAL.** `DrivineExtractionRunStore` — the durable Neo4j implementation of
  `ExtractionRunStore`, completing DICE #67's storage half. It writes three node labels:
  `(:ExtractionRun)` keyed `(contextId, runId)` for the header,
  `(:ExtractionRun)-[:RECORDED]->(:ExtractionRunInvocation)` keyed
  `(contextId, runId, invocationIndex, attempt)` for one attempt at one planned model call, and
  `(:ExtractionRun)-[:ENDED_BY]->(:ExtractionRunTerminalWrite)` keyed `(contextId, runId)` for the
  fingerprint of the write that ended the run. Every key is tenant-qualified, and unlike
  `DrivineDriftReportStore` the tenant needs no `ctx:`-prefixed stand-in: that store's scope is
  nullable and a Cypher MERGE cannot key on a null, while a run's tenant never is, so the plain value
  is already an injective key.
  **Compare-and-set is one Cypher statement, and it holds across processes rather than only across
  threads.** The statement takes an exclusive node lock with `SET n.casLock = $lockToken` before it
  reads the run's status, so a second transaction blocks and then reads at read-committed — after the
  first committed — and takes the no-op branch. The lock token is a fresh UUID on every call so the
  write is always a real change rather than a no-op a database may optimize away before locking, and
  no index carries `status` or the terminal fingerprint, so the planner cannot serve the post-lock
  read from an index entry it read at MATCH time. Underneath that argument sits a fact: the terminal
  write is a `CREATE` of the terminal-write node under a uniqueness constraint, so two writers that
  both read a run as `RUNNING` cannot both commit. The loser's transaction rolls back whole, the
  store catches the violation, re-reads the recorded fingerprint in a fresh transaction, and answers
  replayed or conflict. The constraint's sufficiency is measured: removing the lock leaves every
  race test green, and removing both produces six racing writers all reporting `APPLIED` and three
  contradictory endings recorded for one run. The lock's rests on the documented isolation argument,
  which is why the constraint exists.
  **The fingerprint is stored verbatim and compared verbatim, never re-derived.** The node carries the
  exact string `ExtractionRunTransition.fingerprint` computed, so a correct retry that happened after
  another attempt was recorded still replays; a store deriving a digest from the stored run would
  reject it. That string is the `xrun-terminal:v2` digest of the transition's identity, so the counts
  and failures a terminal write carries ride into the header beside it and reach none of the compared
  bytes; the store keeps no comparison of its own that could fall out of step.
  **A run that ends announces itself once, when the write is durable.** `transition` hands an
  `ExtractionRunTransitioned` to the listener the store was constructed with, defaulting to
  `DiceEventListener.DEV_NULL` the way the in-memory reference's does. Exactly one call per run
  reaches that branch, for the schema reason above: reaching it means having created the
  terminal-write node. A replay, a rejected write, a `save`, a `recordInvocation`, and the writer that
  lost the race all announce nothing. When the store owns the transaction the listener runs once the
  template has committed; when a caller's transaction is active the announcement is registered against
  that caller's commit, so a rollback drops it and no consumer hears about a run nothing can read back. The
  six event cases the contract suite added run against Neo4j unmodified.
  **Failures are stored in the closed vocabulary and nothing else fits.** A run's failures are one
  JSON array on the header node, each element carrying `code`, `stage`, `providerStatus`, a measure as
  a quantity and a value, `at`, and the attempt it names as an index and an attempt — eight fields,
  written flat, with optional ones stored as nulls so every failure stores the same keys. No property
  holds free text, because `ExtractionFailure` has no text-shaped field to write from. A round-trip
  test reads the properties Neo4j actually holds and checks the key set it finds matches an allowlist
  the test states itself, so an added `detail` column fails the build before it reaches a graph, and a stored
  failure holding half a measure or half an invocation id is refused on read.
  **A header write cannot touch a child row.** Invocation records are their own nodes, so `save` has
  no way to delete one — the contract's merge-don't-replace rule falls out of the graph model instead
  of being implemented. One consequence: a durable store keeps identified rows rather than the order a
  caller listed them in, so it returns attempts in plan order. `invocationsOf` is plan order in both
  backends, and the lineage slice below makes `ExtractionRun.invocations` plan order too, so the two
  agree on the whole run rather than only on that one read.
  **Every page scopes in the query ahead of its `LIMIT`**, excludes rows with no sort key (Neo4j sorts
  null largest, so one would sort to the front of a `DESC` order, spend a slot, and then be dropped by
  the mapper), and skips corrupt rows with a warning rather than failing the whole read. `runsOfRoot`
  is one indexed lookup on the denormalized root. The chain walk is client-side and bounded to `limit`
  keyed lookups in one read transaction, cycle-safe and tenant-scoped at every hop: a parent is a
  property rather than a relationship, because a run can name a parent not yet stored, and this module
  takes no APOC dependency. The store passes the whole `AbstractExtractionRunStoreContractTest` suite
  alongside the in-memory reference, plus Drivine-specific integration tests for multi-writer
  compare-and-set, cross-tenant fail-closed with identical run ids in two tenants, full-fidelity row
  round-trip, corrupt-row skip, and the privacy contract asserted over the properties actually
  written. Design note:
  [docs/design/extraction-runs.md](docs/design/extraction-runs.md).
  **Compatibility: additive, and hosts must declare new schema.** No existing class loses a member and
  no behaviour changes; `DrivineExtractionRunStore`, `ExtractionRunSchema`, `ExtractionRunRowMapper`
  and `ExtractionInvocationRowMapper` are new types in `com.embabel.dice.storage`. Nothing is
  auto-configured yet, so a host opts in by declaring the store bean and a `SchemaCatalog` carrying
  `ExtractionRunSchema.specs()`. That catalog is **eight new schema items**, and the three constraints
  are required rather than advisory — a MERGE on a natural key is race-free only under one, and the
  third is what makes the compare-and-set a schema fact:
  - `UniquenessConstraintSpec("ExtractionRun", ["contextId", "runId"])`
  - `UniquenessConstraintSpec("ExtractionRunInvocation", ["contextId", "runId", "invocationIndex", "attempt"])`
  - `UniquenessConstraintSpec("ExtractionRunTerminalWrite", ["contextId", "runId"])`
  - `RangeIndexSpec("ExtractionRun", "contextId")` — the tenant page; a composite index cannot stand
    in, because Neo4j will not use one for a predicate on only its leading property
  - `RangeIndexSpec("ExtractionRun", ["contextId", "rootRunId"])` — the whole-lineage read
  - `RangeIndexSpec("ExtractionRun", ["contextId", "parentRunId"])` — one hop down the parent axis
  - `RangeIndexSpec("ExtractionRun", ["contextId", "startedAtEpochSecond"])` — the paging sort key
  - `RangeIndexSpec("ExtractionRunInvocation", ["contextId", "runId"])` — one run's attempts

  No stored data changes and no migration is required: no released DICE ever wrote these labels. One
  new bound a host should know about — `ContextId` accepts any non-blank string and the tenant is the
  leading property of every key here, so the store rejects a tenant id longer than 1024 characters on
  the write path rather than letting Neo4j fail the write mid-extraction with an index-key-size error.
  Reads are uncapped, because a read for a longer tenant matches nothing by construction. Every new
  type carries `@ApiStatus.Experimental` and the shapes may still move while the remaining #67 slices
  land.
  **Race detection keys on the driver's status code now, and message text no longer matters.**
  `Neo4jErrors.isUniquenessViolation` walks the cause chain for a `Neo4jException` whose `code()` is
  `Neo.ClientError.Schema.ConstraintValidationFailed`, and both `DrivineExtractionRunStore` and
  `DrivinePropositionRepository` call it to tell a lost compare-and-set race apart from a real
  failure. `dice-storage` now declares the `neo4j-java-driver` dependency it already ran with
  through Drivine, so the exception class it checks is visible at compile time too.
  **Compatibility: additive.** No public signature changes.

- **EXPERIMENTAL.** Extraction-run lineage: a stored claim can now be traced to the runs that
  produced it, and the canonical id it was stored under is no longer thrown away. Two halves.
  **Canonical ids come back from a save.** `DrivinePropositionRepository.save` has always answered a fresh
  insert of text it already holds with the proposition it already holds — a different id from the one
  extraction minted — and `PropositionStore.saveAll` returns `Unit`, so callers never learned it. Any
  edge, projection or grounding link written afterwards against the minted id points at a node that
  was never stored. Two additive calls carry the answer back:
  `PropositionStore.saveAllReturningCanonical` does the same writes as `saveAll` and returns a
  `PropositionPersistenceResult` — the stored proposition per input, in input order, plus the
  input-id to stored-id map — and `PersistablePropositions.persistReturningCanonical` does the same
  persistence `persist` does with structural relationships wired against what the repository
  returned. The result type publishes two views that are not interchangeable:
  `canonicalPropositions` is positional and can repeat when two inputs deduplicate onto one,
  `canonicalIds` is the distinct set for writes that should happen once per stored proposition, and
  `distinctCanonicalPropositions` is that same view with the objects attached — what structural
  wiring, projection and grounding run over, so inputs that deduplicated together are one unit of
  downstream work rather than one per input, which would repeat idempotent edge writes and inflate
  the records written about them. `of` also rejects a canonical result carrying a different
  `ContextId` from its input: a foreign-tenant proposition has no business reaching a link at all,
  so the check belongs where the object enters the pipeline. It
  also rejects one stored id answered under two different contexts, which each per-position check
  would pass individually while the resolution step handed the earlier position the other tenant's
  object. When
  one batch names an id twice — two revision results touching one original — every position reports
  the store's *last* answer for it, because a replace-by-id store overwrites the first and the first
  object is stale from that moment; resolving rather than rejecting matters because `of` runs after
  the saves, so throwing would fail an extraction whose propositions are already written. One input
  id answered with two *different* stored ids is still rejected.
  `DrivinePropositionRepository` itself needed no change — the canonical id was already in its
  return value, and it was being dropped a layer up. `EventEmittingPropositionRepository` overrides
  the new call for the same reason it overrides `saveAll`: Kotlin's `by delegate` forwards an
  interface default straight past the decorator's own `save`.
  **The relation.** `(:Proposition {id, contextId})-[:PRODUCED_BY_RUN]->(:ExtractionRun {contextId,
  runId})`, behind the new `PropositionRunLinkStore` with `InMemoryPropositionRunLinkStore` in `dice`
  main sources and `DrivinePropositionRunLinkStore` in `dice-storage`. Many-to-many in both
  directions, which it has to be: one claim is produced by many runs whenever a re-extraction
  deduplicates onto a proposition an earlier run created, and both runs are true answers to "what
  produced this?". The edge carries no properties, so a replay has nothing to disagree about and the
  write is a plain `MERGE`. It is a **dedicated surface rather than four methods on
  `ExtractionRunStore`**: the tenant guard has to know whether a *proposition* exists in a tenant,
  which a run-header store cannot answer, and welding "what runs exist" to "what claims a run
  produced" would make the in-memory run store grow a proposition index it has no business holding.
  Both reads are bounded by a positive limit and ordered by id ascending — repeatable without joining
  a run header for its start time, which a caller wanting newest-first can do through
  `ExtractionRunStore`.
  **The write is tenant-guarded and the reads fail closed.** Every statement names `contextId` on
  both endpoints, so a cross-tenant edge is not expressible. `link` additionally resolves the run and
  then every proposition inside the run's tenant before writing, because "matched nothing" and "you
  asked to link a neighbour's claim" are the same silence; an id that resolves in another tenant or
  nowhere at all raises `PropositionRunLinkScopeException` naming it, and one out-of-scope id rejects
  the whole batch with nothing written. **The preflight names, the write decides.** Validation and
  the `MERGE` are separate statements, so under read-committed a proposition deleted or re-tenanted
  between them would pass the check and be gone by the write — so the Drivine statement counts its
  own matches (`WHERE size(ps) = $expected`) in the snapshot it writes in, and the caller compares
  the returned count against the batch size and rolls back on any mismatch. Both backends' reads
  also resolve against live endpoint state rather than a remembered link, so deleting a proposition
  removes its lineage from both directions on either backend, as detaching the node already did on
  a graph.
  **Run identity stays out of source provenance.** Nothing here touches `ProvenanceEntry` or
  `SourceLocator`, and that is asserted both behaviourally and structurally. Folding a run into
  source identity would make evidence from two runs over one document look like evidence from two
  documents, and would change what `SourceLocator.key()` means — which is the `:Source` node's key.
  The headline invariant is measured on Neo4j: two runs over identical content leave **one
  proposition, one source grounding, two run links**.
  Design note: [docs/design/extraction-runs.md](docs/design/extraction-runs.md).
  **Compatibility: additive, with one behavioural change scoped to run-present flows and one to an
  unreleased experimental type.** No existing class loses a member and no signature moves.
  `PropositionStore.saveAll` keeps its `Unit` descriptor and its body; `PersistablePropositions.persist`
  is untouched, and a test asserts that with nothing deduplicated the two persist paths write
  identical edges. `IncrementalPropositionExtraction` gains a `withRunLineage(store)` method rather
  than a constructor parameter, and that is a deliberate ABI choice: Kotlin compiles a constructor
  with default arguments into one synthetic `<init>(...every parameter..., int mask,
  DefaultConstructorMarker)`, which is what a precompiled Kotlin caller links against whenever it
  omits an argument. Appending a defaulted parameter rewrites that descriptor and breaks every such
  caller with `NoSuchMethodError`; `@JvmOverloads` does not help, because it republishes the Java
  overloads those callers never touch. Adding a method adds API; appending a defaulted parameter
  moves one. `RunLineageBinaryCompatibilityTest` pins the synthetic descriptor, every
  `@JvmOverloads` arity, and that no constructor mentions the lineage store at all. The binding is
  **one-time**: a second `withRunLineage` call throws `IllegalStateException` rather than silently
  swapping or clearing the store an in-flight extraction is about to record against.
  **Compatibility: behavioral, every extraction flow — a fix.** `persistAndProject` now wires
  structural relationships, graph projection and grounding against the propositions the repository
  returned, on every call, with or without a run. It used to do that only when a
  `SourceAnalysisContext.currentRun` was present and to use the pre-save objects otherwise, which
  made an audit setting decide whether the graph was written correctly: a host that turned on
  extraction runs silently got different edges, and a host that did not kept writing edges against
  ids the store does not hold. Under dedup or merge those phantom pre-save ids reached projection and
  grounding, so the edges pointed at nodes that were never stored — the same class of defect the
  `POST /extract` response fix above closed, arriving here in the write path. Audit
  metadata never changes product behaviour: a run now adds a lineage write and nothing else, and a
  test runs the same extraction with and without one and compares everything except that write.
  Hosts that never passed a run get corrected edges under dedup without changing a line. Lineage is
  now written **right after the save, before structural wiring, projection or grounding run**, so a
  claim is attributed the moment it exists, not once the rest of the pipeline has also succeeded on
  it. **Compatibility: behavioral.** A `STRICT` failure now reaches the caller with only the save
  done: canonical claims persisted, structural edges not wired, projection not run, grounding not
  run, and no `PRODUCED_BY_RUN` edge. A host that previously saw a `STRICT` failure arrive with a
  fully wired, projected and grounded extraction behind it now sees the failure sooner and with less
  work done, because none of that later work runs until attribution has succeeded. `LENIENT` still
  reaches the old end state and reports success: the link write is skipped and every later pass runs
  regardless. The split of `persistReturningCanonical` into `persistCanonicalPropositions` and
  `wireStructuralRelationships` stays, both published, the original preserved as their composition,
  because the canonical propositions a save returns are what lineage and every later pass wire
  against. An earlier cut of this slice ran lineage last, on the reasoning that a `STRICT` failure
  should leave a complete extraction behind with only the audit edge missing; that ordering meant a
  claim could sit fully wired, projected and grounded with nobody able to say which run produced it,
  for as long as the pipeline kept running past the save. Attribution is now checked before any of
  that work happens, so a lineage failure means the later passes never ran, and the honest report of
  that is a saved, unattributed claim with nothing built around it yet.
  **Attribution fails loud by policy.** A new `LineageFailurePolicy` says what happens when lineage
  cannot be written, and `STRICT` is the default. Under it, two things fail the extraction: an
  analysis carrying a run with no `PropositionRunLinkStore` bound, and a link write that throws. Both
  used to be swallowed — the missing store returned quietly and every `RuntimeException` went to a
  log line — so the two failures an operator most needs to hear about, lineage wired wrong and
  lineage refusing writes, both reported success. An audit surface whose absence is silent is worth
  nothing at the one moment it is consulted. `LENIENT` restores the old behaviour for a host that has
  decided the claims outweigh their attribution and says so in configuration; the failure carries its
  cause either way, so a scope rejection and an outage stay distinguishable. Bound with the store:
  `withRunLineage(store, policy)` is a second overload, for the same descriptor reason the
  one-argument form exists at all. Failures raise
  `LineageNotRecordedException`. An analysis that saved nothing records nothing and fails under
  neither policy.
  **The async event path is as loud as a direct call** (PR #101 review). `extractPropositions`
  used to swallow every exception from an event-published extraction, so a `LineageNotRecordedException`
  under `STRICT` was logged at `warn` and lost while the same inputs on a direct call failed. It is
  now logged at `error` with the run key and rethrown to the publisher; the queue drain keeps going
  past a failing event and raises the first failure once the queue is empty. **Compatibility:
  behavioral.** A host publishing `SourceAnalysisRequestEvent`s with a run and `STRICT` lineage
  now sees the failure where its event multicaster reports listener exceptions; under `LENIENT`
  nothing changes.
  **What joining a caller's transaction covers, exactly.** The lineage write joins a caller's
  transaction and never opens its own: `REQUIRES_NEW` would suspend that transaction, and a suspended transaction's
  uncommitted propositions are invisible, so a host wrapping extraction in `@Transactional` would get
  fail-closed lineage on every extraction. Joining means Spring marks the participating transaction
  rollback-only when `link` throws — Drivine overrides `doSetRollbackOnly` and the flag is set — but
  the flag is write-only: `DrivineTransactionObject` does not implement `SmartTransactionObject`, so
  Spring cannot see it and Drivine never reads it when committing. Propagated, then dropped, and
  pinned by a test that goes red if either changes. The guarantee therefore covers the failures
  `link` raises itself, all of which are thrown after its statements succeeded. It does **not** cover
  a statement that fails at the server, which terminates the transaction beneath Spring where no
  catch reaches; a test injects that and measures the cost. Under `STRICT` a raised failure reaches
  the caller, so inside a host's `@Transactional` the claims and their lineage roll back together —
  which is what strict attribution asks for. Hosts that do not wrap extraction in a
  transaction are unaffected, since each save has already committed. DICE #67 slice 10 closes the
  window by committing claims before recording lineage.
  **Behavioural for equality, on an unreleased type:** `ExtractionRun.invocations` is now normalized
  to plan order — `(invocationIndex, attempt)` — at construction, so `equals`, `hashCode` and
  `toString` are canonical and the two store backends return equal runs for one call sequence. It
  used to keep the order the caller supplied, which is the order calls came back, which is not a fact
  about the run. `invocationsInPlanOrder()` is now the identity and stays as a named call.
  `sourceRevisions` is deliberately left alone: the order sources were read in is data. Nothing has
  released `ExtractionRun` — the type is `@ApiStatus.Experimental` and arrived earlier in this same
  unreleased train — so no consumer can be depending on the old order, but the change is called out
  because a caller comparing runs or reading `invocations[0]` would see it.
  **No new schema and no migration.** `ExtractionRunSchema.specs()` is unchanged: both endpoint
  labels already carry the uniqueness constraints these statements seek on, and a relationship has no
  key of its own, since `MERGE` on a pattern between two matched nodes creates at most one edge and
  Neo4j locks the endpoints when it decides to create. Duplicate `PRODUCED_BY_RUN` edges are pinned
  from both sides: the in-memory store keeps the relation as a set behind one monitor and a
  concurrency test drives eight threads at one pair, and the Drivine store counts the relationships
  themselves after linking the same pair twice, because every read in the contract returns refs and
  ids, so a duplicate edge is invisible to all of them. A relationship-level uniqueness
  constraint is not available to back this up: Drivine's schema vocabulary is node-scoped
  (`UniquenessConstraintSpec` takes a label), so there is nothing to declare in a `SchemaCatalog`.
  `ExtractionRunSchema` gains a `PRODUCED_BY_RUN_REL` constant.
  **Auto-configured behind an off-by-default property.** `dice-storage-autoconfigure` registers
  `DrivineExtractionRunStore`, `DrivinePropositionRunLinkStore` and the run schema catalog on two
  conditions: `embabel.dice.store.type=graph`, and a new
  `embabel.dice.extraction.runs.enabled=true`. The property defaults to false, so a host that
  upgrades gets none of the three until it asks for them. They used to be declared only by
  `dice-storage`'s own `TestApplication`, so the suite exercised them and no host could get them
  without writing the beans by hand; a host that declares its own keeps them, under the same
  `@ConditionalOnMissingBean` posture as every store beside them.
  **The in-memory link store prunes what it can see is gone** (PR #101 review). A read that finds a
  link whose proposition is gone altogether drops the id, and an emptied run
  entry with it, so the reference store's memory stops growing with deleted claims; re-saving the
  same id does not revive the link. Since nothing reads on a host's behalf, the store also takes a
  `maxRuns` constructor parameter, defaulting to 10,000 and added last so `@JvmOverloads` keeps the
  existing Java descriptor, and past it evicts the links of the runs linked earliest once the run
  store says they have ended; a run still `RUNNING` keeps its links, and a breach with nothing to
  evict logs once. **Compatibility: additive.** Every read answers as before, and every existing
  constructor call keeps compiling.

  The property exists because of what registration writes. The schema catalog goes to Drivine's
  schema manager, which ensures it on startup, so turning the flag on adds three uniqueness
  constraints and five range indexes to the host's database. The constraints are
  `ExtractionRun(contextId, runId)`,
  `ExtractionRunInvocation(contextId, runId, invocationIndex, attempt)` and
  `ExtractionRunTerminalWrite(contextId, runId)`. The indexes are `ExtractionRun(contextId)`,
  `ExtractionRun(contextId, rootRunId)`, `ExtractionRun(contextId, parentRunId)`,
  `ExtractionRun(contextId, startedAtEpochSecond)` and `ExtractionRunInvocation(contextId, runId)`.
  The two stores stay unreachable until a caller names a run on an `ExtractionRequest`, and lineage
  additionally has to be bound with `withRunLineage`. With the flag off the schema manager is handed
  no run specs at all, and a test asserts that across every `SchemaCatalog` bean in the context. A
  host constructing `InMemoryExtractionRunStore` for itself is untouched by the flag either way. No
  released DICE ever wrote this relationship type. Every new type carries `@ApiStatus.Experimental`
  and the shapes may still move while the remaining #67 slices land.

- `IncrementalPropositionExtraction` records an event's window only after its claims are stored.
  Before, the window was recorded ahead of the write, so a failed or rolled-back write lost it for
  good. Now a failed store leaves the window unrecorded, and the next event for that source analyses
  it again. Projection and grounding run after the window is recorded. From the store step onwards,
  an exception reaches the caller of `extractPropositions`, as a STRICT lineage failure already did.
  Failures that projection and grounding only count are not thrown. Every exception that reaches the
  caller is unchecked. A failed write is thrown the way `PersistOutcome.persistedOrThrow()` throws it,
  and any other checked exception is wrapped in a `RuntimeException` that keeps it as the cause.
  Each call runs its own event on its own thread. A call from another thread waits for the lock
  instead of handing its event to the running one, so one caller's failure cannot roll back another
  caller's work. A call made from inside a run on the same thread, such as from a save listener, is
  queued and runs after the current window is recorded. After the first failure only the events
  queued at that moment run, and the first failure is thrown; later ones are logged. A failure while
  building the context or analysing the window is still logged, and the window is retried. A
  `LineageNotRecordedException` is always thrown, also when it comes before the store step. If the
  thread's interrupt flag is set, the run stops, the flag stays set and queued events are dropped.
  A caller whose own event never ran, because it was interrupted before or while waiting for the
  lock, gets a `CancellationException` so a host transaction can roll back. Callers waiting for the
  lock run in the order they arrived. A direct caller waits at most 30 seconds for another extraction
  and then gets the new, experimental `ExtractionBusyException`, which is safe to retry, so a caller
  inside a transaction releases its database locks instead of waiting on an extraction that needs
  them. Published events wait without a limit, because they hold no caller's transaction. The next event for the source analyses the window again. A store or pipeline that catches an
  interrupt must set the flag again. With the default writer, a run link failure that leaves the
  claims stored records the window, so the claims are not stored again, and then throws. Any other
  failed write leaves the window unrecorded. `analyze` still records the window before it returns. A
  host doing one-time processing keeps its chunk history in the same transactional store as the
  claims (the Drivine stores do this) and calls `extractPropositions` inside a transaction. Without
  a transaction, a write that fails part way is retried, and the retry can add the window's claims
  again. A transaction does not stop two concurrent transactions from analysing the same window, so
  serialize those through the commit. The listing of every stored proposition after an extraction
  moves from `info` to `debug`, and a failure in that listing no longer fails the extraction. It now
  lists only the propositions that extraction stored, from memory, without reading the store again.
  The per-extraction summary at `info` still names the claims it extracted. A published
  `SourceAnalysisRequestEvent` no longer runs through `@Async`. It is handed to a single thread DICE
  owns, with a queue of 1,000 events, and the publisher returns at once, so waiting events never hold
  threads of the application's pools. An event the queue cannot take is logged at `error` and
  dropped, and the next event for the source analyses the window again. If the application defines
  exactly one `TaskDecorator` bean, each event is decorated with it on the publisher's thread, so a
  tenant or no-logging context still reaches the extraction. Bind your own executor with the
  experimental `withEventExecutor(Executor)` for any other decorator or a different queue size.
  DICE's thread does not inherit thread-locals, so one publisher's context never carries over to
  later events, and once `close()` runs no new events go to either executor. The extractor is now `AutoCloseable`,
  and `close()` gives queued events 30 seconds to finish when the Spring context shuts down.
  **Compatibility: behavioral.**

- A window that `IncrementalPropositionExtraction` leaves unrecorded is logged at `error` with its
  source, its context and its item range, and the exception is attached. This happens when storing
  the window's claims fails, and when recording the window in the chunk history store fails. The
  exception that reaches the caller may not name the source, so a window that fails on every event
  could not be traced back to it. **Compatibility: additive.**

- An incremental window's chunk id is derived from the context, the source id, the window bounds
  and the window text, and is shaped as a UUID. Before, every window got a random UUID. When a
  write without a transaction fails part way and the same window is analysed again, the retry now
  has the same chunk id. With revision on, a claim the failed write already stored is merged as a
  replay instead of being reinforced a second time, as long as the reviser matches it and the
  source locator and source revision are unchanged. A window whose failed attempt ran on an
  earlier version is reinforced once by its first retry. This applies to `PropositionIncrementalAnalyzer`,
  `EntityIncrementalAnalyzer` and `IncrementalPropositionExtraction`. Analysing the same window
  again after `ChunkHistoryStore.clearByContext` also gives the same chunk id. Stored chunk ids are
  not changed. **Compatibility: behavioral.**
