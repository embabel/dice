# Source item attribution: not counting a replayed fact again

The attribution rule stops a fact extracted from a growing conversation from counting again when a
window repeats items it already saw. Evidence the stored fact already holds does not reinforce it.
Each incoming proposition that brings new evidence reinforces the stored fact once, even when it
cites several new items. For example, one suggestion citing two new messages adds both ids but
reinforces once. A proposition the batch dedup drops adds nothing (see #272). This addresses
issue 185: an overlapping window re-extracts a fact from messages it already saw, and the stored proposition's reinforce count and confidence rise with each window
instead of with each new piece of evidence.

## What the code enforces

| Part of the rule | Where it holds |
| --- | --- |
| Items, window text, already processed, one-time effect | `AbstractIncrementalAnalyzer.kt:218-258`, `WindowItemsTest` |
| Matching labels to grounding ids | `LlmPropositionExtractor.kt:303-329` and `:403-404`, `LlmPropositionExtractorGroundingTest` |
| The prompt for a labelled window | `existing_propositions.jinja:1-10`, `PropositionExtractionTemplateTest` |
| Provenance of an attributed fact | `PropositionPipeline.kt:611-645` (`stampProvenance`), `ItemProvenanceStampTest` |
| Replay through the reviser | `ItemAttributionReplayContractTest` |
| Duplicates in one batch | `LlmPropositionReviser.kt:272-282` (`reviseAll`), `ReviseAllBatchMergeTest` |
| Same-text collapse in the Drivine store | `DrivinePropositionRepository.kt:333-380`, `DrivineDuplicateGroundingIntegrationTest` |
| Revision queries | `ItemEvidenceSourceQueryTest`, `DrivineItemEvidenceQueryIntegrationTest` |
| End to end, graph edges, residual cases | `ReplayDoubleCountRegressionTest` |
| Entities | `EntityIncrementalAnalyzer.kt:62`, `EntityLabelledWindowTest` |

The extractor maps the item numbers the model returns in `grounding` to the grounding ids of those
items. When no number is valid, the fact is grounded on the window chunk id. An ordinary chunk is
unchanged: its facts are grounded on the chunk id.

## The problem

An incremental analyzer cuts a source into windows that overlap. A fact grounded on the window
chunk id looks new in every window, because every window has a different chunk id, different
offsets, and for a growing conversation a different revision. `reinforce` returns the stored fact
unchanged only when it already holds every grounding id, provenance entry and source id of the
evidence (`Reinforcement.kt:58-66`), so the reviser reinforces the stored fact once per window.
Attribution makes the source item, such as one message, the unit of evidence.

## Analyzer

### Items

`IncrementalSource.itemId(index)` defaults to `"<source id>#<index>"`, where the index is the
absolute position in the source (`IncrementalSource.kt:60`). A blank id, or one repeated inside a
window, is rejected (`AbstractIncrementalAnalyzer.kt:225-233`). There is no length limit.

Each item has a grounding id, `WindowItems.groundingId(contextId, sourceId, itemId)`
(`WindowItem.kt:127`). It is a UUID scoped by context, so two tenants with the same conversation
id never share one. Ids never enter the prompt.

Preconditions the host must meet:

- an item's id is the same on every call and unique within its source;
- the formatter is deterministic.

### Window text

Each item is formatted alone, under a line `--- item <n> ---`, where `n` is the 1-based position
in this window (`AbstractIncrementalAnalyzer.kt:234-237`). Items are joined by a blank line.
`WindowItems.of(chunk)` (`WindowItem.kt:91`) lists `WindowItem(id, itemId, startOffset, endOffset)`
in window order. A formatter is called once per item.

```
--- item 1 ---
Alice: I moved to Berlin last year.

--- item 2 ---
Bob: I work at Acme.
```

### Already processed

The check hashes the item grounding ids together with the window text
(`AbstractIncrementalAnalyzer.kt:247-255`). A recorded window is skipped. A window whose store
failed is analysed again. Equal message bodies at other positions, or in other sources, are
analysed, because their item ids differ.

### Entities

`EntityIncrementalAnalyzer` extends the same analyzer (`EntityIncrementalAnalyzer.kt:62`), so
entities share the windowing and see the labelled text. They get no attribution, and entity
resolution keeps no growing count.

### One-time effect

The window text holds the `--- item N ---` labels and each item's formatted body. The item ids
and their grounding ids sit in the chunk metadata, not in the text. The processed-window hash
covers both the grounding ids and the text, so a window in flight across the upgrade has a new
hash and counts once more.

## Contract for attributed facts

An attributed fact is one grounded on item grounding ids. An extractor and the pipeline build it,
and the reviser and stores treat it, by these rules.

### Matching

Matching applies only to a chunk from an incremental window. The `grounding` values the model
returns on a `SuggestedProposition` are compared with the label numbers of the chunk.

| Values that equal a label number | Grounding of the fact |
| --- | --- |
| one or more | the item grounding ids of those items only |
| none | the window chunk id |

Any other chunk ignores the model's `grounding`.

### Provenance of an attributed fact

An attributed fact gets one provenance entry for each item it cites:

| Field | Value |
| --- | --- |
| `locator` | `context.sourceLocator ?: ContentAddressedLocator(itemHash)` |
| `chunkId` | the item grounding id |
| `contentHash` | `itemHash`, the hash of the item's formatted text without its label |
| offsets, `sourceRevision` | null |

The fact holds no window chunk id. A window id, window offsets, or a growing conversation's
revision would make the same item look new in every window.

A replay needs the same item id, the same source locator, the same formatted item text (the body
as the analyzer formats it, which is what gets hashed) and no additional evidence. Citing one more
message adds evidence, so it reinforces once. A host that changes the locator makes the same item
count again. So does an edited message, even one with only a full stop added, because its text hash
changes and the edit is new evidence that counts once.

One item can hold more than one provenance entry over time. Editing a message adds an entry for the
new text. Reverting the edit to text the item held before adds nothing, because that entry is
already there. So the rule does not promise exactly one entry per item.

### Revisions

Attributed evidence carries no source revision. For an incremental run, an exact-revision query
matches a fact only through its window entries. A revisionless query matches it through its item
entries. A fact with both can match both queries, but a window entry matches a revision query only
when it carries that revision. A source with no revision gives entries with a null revision. Both the
source-key query and the revisionless query match those, and an exact-revision query leaves them
out. See [source-revisions.md](source-revisions.md).

### Duplicates in one batch

When one batch holds the same statement more than once, for example once for each of two
messages, revision keeps the first copy and drops the later ones, as it did before this change.
Two copies count as the same statement when their canonical text matches. A later copy's extra
grounding and provenance are not merged into the copy that is kept, so that evidence is lost.

### Graph edges and lookups

Graph edges and lookups by grounding see item grounding ids, written the same way window ids are
written. A lookup by window id still finds older facts and fallback facts. A fact saved before the
upgrade and reinforced after it holds both kinds of id. An attributed fact keeps no link to its
window, because the history store keeps only the end bookmark and the window hashes.

### Residual cases

- A fact attributed to different items in two windows counts twice.
- A fallback fact counts as before.
- When one batch holds the same statement twice, the later copy is dropped, so its extra
  grounding is not merged into the fact that is kept. If the first copy replays a stored fact
  on m1 and the later one cites m2, the batch is a replay and m2 is lost.
- A source that can reorder its items must keep the order stable while the analyzer reads it. The
  analyzer asks for the items and then for each item id, so if the order changes in between, an id
  can be paired with the wrong message. The new evidence then lands on the wrong item and can
  reinforce a fact that was only a replay.
- A message body that contains a line like `--- item 3 ---` can mislead attribution. If that
  label keeps misleading the model, it can add or miss a count in each overlapping window that
  repeats it. For example, with `WindowConfig(3,2,1)`, a `--- item 3 ---` line inside m3 and a
  model that always answers `3`, three overlapping windows credit m3, m4 and m5, which is two
  extra counts.

## Separate problems

Two reinforcements of one stored fact in a single save (issue 212), and revisions that re-confirm
unchanged facts, are tracked on their own.

## Tests

`ItemAttributionReplayContractTest` stores a fact grounded on one item and replays it through the
reviser:

| Incoming fact | Result |
| --- | --- |
| same item, equal entry | replay, stored id returned, count and confidence unchanged |
| that item and a second one | counts once more |
| that item and a window chunk id | counts once more, which is why the window id is left off |
| that item under a different locator | counts once more |

`SuggestedPropositionGroundingTest` covers reading `grounding` from the model's JSON and its
description.
