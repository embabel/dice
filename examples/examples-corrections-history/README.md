# Corrections and History

A desk that hears about one customer account, "acme", from the billing system and from support
chat. Some messages repeat what is already known, some back it up, some contradict it, and some
report that it changed. DICE revision compares each new fact with the stored ones and decides
which, and the trust it gives each fact depends on where the fact came from.

## Run

[Install DICE](../README.md#build), then run the example from the repository root.

```bash
./mvnw -B -f examples/pom.xml -pl examples-corrections-history -am verify
```

The example runs as tests. `CorrectionsApplication` is the Spring Boot configuration they start.
`CorrectionsDesk.tell(source, messageId, text)` runs one message through the pipeline, stores
the outcome and returns what revision decided for each fact.

An annual invoice claim and a monthly invoice claim are a source disagreement. The revision
pipeline keeps the earlier claim as `CONTRADICTED`. When billing confirms a plan change with
an effective date, the application can record a dated replacement using
[the SQLite world progression example](../examples-backend-swap/README.md#record-an-accepted-plan-change).
The SQLite writer keeps the old period as `SUPERSEDED` and links it to the new one.

## Modules

The example is one package, `example.dice.corrections`. `ModularityTests` uses Spring Modulith
to keep any package added under it free of dependency cycles.

| Package | Public types | Package-private |
|---|---|---|
| `corrections` | `CorrectionsDesk`, and the schema types `Customer`, `Plan` | `CorrectionsApplication`, `CorrectionsMemory`, `PredicateStampingReviser`, `SourceAuthority`, `StoryEmbedder` |

## DICE usage

| Step | Where | What to read |
|---|---|---|
| Define a schema | `CorrectionsMemory.correctionsSchema` | Two domain types passed to `DataDictionary.fromClasses`. The model tags mentions with these names. |
| Give the fact store an embedder | `CorrectionsMemory.propositionRepository`, `StoryEmbedder` | `InMemoryPropositionRepository` scores stored facts by cosine similarity. `StoryEmbedder` gives each story sentence a fixed vector in place of a real embedding model, so the same facts are similar on every run. |
| Revise new facts | `CorrectionsMemory.propositionReviser`, `CorrectionsMemory.propositionPipeline` | `LlmPropositionReviser` joined to the pipeline with `withRevision`. Each new fact comes back as new, merged, contradicted or generalized. Only the same claim merges; a similar one is stored as a separate fact, linked to the stored one under `dice.revision.similarTo`. |
| Weigh sources | `SourceAuthority` | An `AuthorityResolver` that reads each fact's `ConnectorRef`: billing is `PRIMARY` and chat is `DERIVED`. `AuthorityWeightedTrustScorer` turns the tier into a trust score of 0.9 or 0.6 under `dice.trust.score`. |
| Tell a change from a contradiction | `PredicateStampingReviser` | `TemporalConflictDetector` only treats a conflict as the world moving on when the fact's predicate is one that changes, such as `status`. DICE has no predicate hook in the pipeline, so the reviser is wrapped and stamps `status` on every fact that mentions a plan. |
| Resolve entities | `CorrectionsMemory.entityResolver`, `CorrectionsDesk.tell` | `EscalatingEntityResolver.withoutVector` looks mentions up by name, so every "Acme" resolves to one entity. |
| Store as one unit | `CorrectionsDesk.tell` | `processText` returns unsaved results. `PersistUnitWriter.inMemory` stores the facts, including the originals a contradiction marked `CONTRADICTED`, and the new entities as one `PersistUnit`. |

`PersistUnit` and `PersistUnitWriter` are marked experimental in DICE.

## Behaviour the tests assert

| Test | Behaviour |
|---|---|
| `ModularityTests.verifiesModuleStructure` | The package structure has no dependency cycle. |
| `RevisionStoryTests.storesTheFirstClaimAsNew` | Turn 1, chat says Acme is on the Pro plan. Nothing similar is stored, so the fact is new. |
| `RevisionStoryTests.mergesAWordForWordRepeatWithoutAskingTheModel` | Turn 2, chat repeats it word for word. The stored fact is merged, gains the second message as grounding, and the model is never asked to classify it. |
| `RevisionStoryTests.mergesIntoTheStoredClaimWhenBillingBacksItUp` | Turn 3, billing says Acme pays for the Pro plan. The model calls it the same claim (`IDENTICAL`), so it merges into the stored fact, which keeps its own wording, with the invoice added to its grounding. A `SIMILAR` answer would have stored it as a separate fact, linked to the stored one. |
| `RevisionStoryTests.storesABroaderClaimAsAGeneralizationOfTheStoredOne` | Turn 4, billing says Acme is a paying customer. The fact is stored as a generalization of the Pro plan fact. |
| `RevisionStoryTests.storesAClaimOnAnotherTopicAsNew` | Turn 5, chat says invoices are paid annually. It is on another topic, so it is new. |
| `RevisionStoryTests.callsAConflictOnAFactThatDoesNotChangeAContradiction` | Turn 6 marks the annual billing claim `CONTRADICTED`. The evidence converter reports the annual and monthly claims as `Evidence.Conflicting`. |
| `RevisionStoryTests.callsANewerConflictOnTheCustomersPlanTheWorldMovingOn` | Turn 7 classifies Pro to Basic as `WorldProgression` during automatic revision. The store records Pro as `CONTRADICTED` and the evidence converter presents it as superseded. |
| `RevisionStoryTests.keepsTheCorrectedClaimsMarkedContradictedRatherThanDeletingThem` | After the story the store holds all five facts. The Pro plan and annual facts are `CONTRADICTED` and kept, not deleted. |
| `HistoryAndTrustTests.defaultRecallLeavesOutTheContradictedClaims` | DICE's `Memory` returns the monthly, Basic plan, and paying customer facts. The test sets the confidence floor to zero to verify the default status filter. |
| `HistoryAndTrustTests.anAccountWithNoClaimsProducesMissingEvidence` | An empty lookup in another account becomes `Evidence.Missing`, with that account named as the search scope. |
| `HistoryAndTrustTests.aHistoryQueryAlsoReturnsTheContradictedClaims` | A query with no status filter is the history view. It also returns the Pro plan and annual facts, marked `CONTRADICTED`. |
| `HistoryAndTrustTests.aFactOnlyChatSaidIsTrustedAsChat` | The annual fact came only from chat, so its `dice.trust.score` is 0.6, the default weight for `DERIVED`. |
| `HistoryAndTrustTests.aFactOnlyBillingSaidIsTrustedAsBilling` | The paying customer fact came only from billing, so its `dice.trust.score` is 0.9, the default weight for `PRIMARY`. |
| `HistoryAndTrustTests.aChatFactThatBillingBackedUpIsTrustedAsBilling` | The Pro plan fact was first said in chat. Billing backed it up in a merge, its provenance gained a billing entry, and its `dice.trust.score` is 0.9. |
| `HistoryAndTrustTests.trustRanksTwoFactsAndTheAppPicksOne` | Trust ranks, app code picks. A helper in the test picks the Pro plan fact over the annual fact because its score is higher. Choosing is the app's job, not DICE's. |

DICE deliberately leaves a contradiction unscored. The monthly and Basic plan facts arrived as
contradictions, so they carry no trust score and the tests do not read one. The facts they
contradicted keep the score they had before.
