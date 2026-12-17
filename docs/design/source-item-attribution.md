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
| Items, window text, already processed, one-time effect | `AbstractIncrementalAnalyzer.kt:208-367`, `WindowItemsTest`, `SourceChangeDuringReadTest`, `WindowChunkIdBoundaryTest` |
| Checking window metadata against the text | `WindowItem.kt:131-177` (`WindowItems.of(chunk, contextId)`), `WindowItemsConsistencyTest` |
| Matching labels to grounding ids | `LlmPropositionExtractor.kt:271-347` and `:452-453`, `LlmPropositionExtractorGroundingTest` |
| The prompt for a labelled window | `existing_propositions.jinja:1-10`, `PropositionExtractionTemplateTest` |
| Grounding from another window | `PropositionPipeline.kt:588-632` (`groundOnThisWindow`), `PropositionPipelineGroundingTest` |
| Provenance of an attributed fact | `PropositionPipeline.kt:633-725` (`stampProvenance`, `itemContentHash`), `ItemProvenanceStampTest`, `ItemHashMalformedTextTest` |
| Replay through the reviser | `ItemAttributionReplayContractTest` |
| Duplicates in one batch | `LlmPropositionReviser.kt:272-282` (`reviseAll`), `ReviseAllBatchMergeTest` |
| Same-text collapse in the Drivine store | `DrivinePropositionRepository.kt:343-565`, `DrivineDuplicateGroundingIntegrationTest` |
| Revision queries | `ItemEvidenceSourceQueryTest`, `DrivineItemEvidenceQueryIntegrationTest` |
| End to end, graph edges, residual cases | `ReplayDoubleCountRegressionTest` |
| Entities | `EntityIncrementalAnalyzer.kt:57`, `EntityLabelledWindowTest` |

The extractor maps the item numbers the model returns in `grounding` to the grounding ids of those
items. When no number is valid, the fact is grounded on the window chunk id. An ordinary chunk is
unchanged: its facts are grounded on the chunk id. Before it trusts any of that, the extractor checks
that the window metadata matches the window text and the window chunk id, and that it uses its
built-in extraction template. If either check fails, the window is treated as one undivided text, as
on main.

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
absolute position in the source (`IncrementalSource.kt:69`). A blank id, or one repeated inside a
window, is rejected (`AbstractIncrementalAnalyzer.kt:223-231`). There is no length limit.

Each item has a grounding id, `WindowItems.groundingId(contextId, sourceId, itemId)`
(`WindowItem.kt:194`). It is a UUID scoped by context, so two tenants with the same conversation
id never share one. Ids never enter the prompt.

Preconditions the host must meet:

- an item's id is the same on every call and unique within its source;
- the formatter is deterministic.

### Window text

Each item is formatted alone, under a line `--- item <n> ---`, where `n` is the 1-based position
in this window (`AbstractIncrementalAnalyzer.kt:232-234`). Items are joined by a blank line.
`WindowItems.of(chunk)` (`WindowItem.kt:91`) and `WindowItems.of(chunk, contextId)` (`:131`) list `WindowItem(id, itemId, startOffset, endOffset)`
in window order. Each item is formatted on its own. It may be formatted again when the analyzer
reads the window a second time to check it did not change, so a source that returns new objects on
every read gets its items formatted twice.
`WindowItems.of(chunk, contextId)` only returns items when the metadata still matches the window
text and the chunk id (`WindowItem.kt:131-177`). It must find one `--- item N ---` line before each item's span, with
N counting from 1, a blank line between items, nothing before the first label or after the last item,
and an item count that agrees with the recorded `start_index` and `end_index`. Metadata that was
edited or lost an entry fails the check. A window that fails is treated as one undivided text, as on
main, so facts are grounded on the chunk id and no item is credited. Without the check, the surviving
entries would be renumbered from 1 and facts would be pinned to the wrong message.

```
--- item 1 ---
Alice: I moved to Berlin last year.

--- item 2 ---
Bob: I work at Acme.
```

### Already processed

The check hashes the item grounding ids, where each item starts and ends in the text, and the window
text, as one key (`AbstractIncrementalAnalyzer.kt:245-246`, `windowKey`). A recorded window is skipped. A window whose store
failed is analysed again. Equal message bodies at other positions, or in other sources, are
analysed, because their item ids differ. An edit that moves text from one message into the next, with
the text and ids unchanged, changes the item boundaries, so it is analysed too.

### Window chunk id

The window chunk id comes from the same key as the history hash: item ids, item boundaries and text,
plus the context, the source id and the window bounds. So a boundary-moving edit gets a new chunk
id. Before, only the bare text went in, and a fact the model named no item for was grounded on the
same chunk id before and after the edit, so the edit counted as a replay. The id's version string went
from `dice-incremental-window-v1` to `-v2`, so an old and a new id cannot clash. The same unchanged
window still gets the same chunk id on every read.

### Reading a window

The analyzer reads a window twice (`readSettledWindow`). It reads the size, the item bodies and then
the item ids. Then it checks that the size is the same and reads the items again. It accepts the
window only if both reads agree: the items are equal, or they still format to the same text. If they
disagree it tries again, up to 3 reads in all. A source that is still changing after that leaves the
window unrecorded for this call, and a later call reads it again. This stops a source that reorders
itself while it is read from pairing a message with another message's id. The first read is copied
into a list before it is formatted, so a source that hands back a live view of its own list cannot
change the first read after the fact. The window's item metadata is also checked against the window
chunk id, which is derived from the items in order, their spans and the text, so items that were
swapped or edited after the window was built fall back to whole-window grounding. A custom
extractor's grounding that names the window's own chunk id next to ids of its own is kept as written.

### Entities

`EntityIncrementalAnalyzer` extends the same analyzer (`EntityIncrementalAnalyzer.kt:57`), so
entities share the windowing and see the labelled text. They get no attribution, and entity
resolution keeps no growing count.

### One-time effect

The window text holds the `--- item N ---` labels and each item's formatted body. The item ids
and their grounding ids sit in the chunk metadata, not in the text. The processed-window hash
covers the grounding ids, the item boundaries and the text, so a window in flight across the
upgrade has a new hash and counts once more.

Every window's chunk id also changes once, because the id now comes from that key and its version
went from v1 to v2. A fact grounded only on the chunk id, which is a fact the model named no item
for, can count once more on its first replay after the upgrade. Facts grounded on items are not
affected by the chunk id. Later windows behave normally.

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

Two checks sit in front of the matching. First, the metadata must match the text (see Window text).
Second, the extractor must be using its built-in extraction template, `dice/extract_propositions`.
That template is the only one trusted to ask the model for item numbers in `grounding`. Any custom
template, including one that includes the built-in one, gets whole-window grounding, as on main, and
the same prompt variables as before. Nothing is rendered ahead of the model call and no prompt text
is searched. On a labelled window the extractor's own `model` and
`labelledWindow` values go in after the caller's prompt variables, so a caller cannot swap in another
chunk's text or switch the instructions off while the labels are still mapped. On an ordinary chunk a
caller may still supply its own `model`.

The pipeline adds a third check after the extractor resolves a suggestion (`groundOnThisWindow`). If
the grounding holds a canonical version 8 UUID, the kind `WindowItems.groundingId` mints, that is not
one of this window's item ids, the pipeline replaces the grounding with the chunk id. That covers
item ids from another context, an id for an item this window does not hold, and an item id on an
ordinary chunk. Every other grounding passes through as on main. That includes the random UUIDs other
chunks get, an empty grounding, and a custom extractor's own ids.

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

Well-formed text hashes with the shared SHA-256 hasher, as before. Text that holds a lone UTF-16
surrogate is hashed from a marker byte followed by each code unit as two bytes. The plain UTF-8
encoder would write a lone surrogate as `?`, so an edit to it would look the same as typing a real
question mark. Now the two are different evidence. This covers item provenance hashes and window
chunk ids. The processed-window history key still uses the shared UTF-8 hasher, so a window that
differs only by a lone surrogate can be skipped as already processed, as on main.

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
- The two-read check (see Reading a window) cannot catch everything. A change that is undone between
  the two reads looks like no change. Two different items that format to the same text and swap
  places look the same too. An item that is changed in place, so that `getItems` hands back the same
  object with new content on both reads, agrees with itself. A source that must be trusted for these
  cases has to keep its order and its items stable while the analyzer reads them.
- Item numbers are trusted by template name. An app that maps the built-in template's name to a
  different template through its own resolver still gets item mapping.
- A direct caller of `resolvePropositions` that bypasses the pipeline has no chunk to check against,
  so the foreign-grounding check does not run. A custom extractor that writes its own version 8 ids
  that are not this window's items has them replaced with the chunk id.
- A window analysed on a DICE version before round 8 has a different chunk id and hash, as described
  under One-time effect.
- A message body that contains a line like `--- item 3 ---` can mislead attribution. If that
  label keeps misleading the model, it can add or miss a count in each overlapping window that
  repeats it. For example, with `WindowConfig(3,2,1)`, a `--- item 3 ---` line inside m3 and a
  model that always answers `3`, three overlapping windows credit m3, m4 and m5, which is two
  extra counts.

## Drivine store

When the Drivine store collapses a duplicate onto its winner, and the winner was deleted before the
merge, the recreate is a checked create. It writes only when no node has that id, and it writes
nothing when one does. So two writers that both find the winner deleted and both recreate it each keep
their grounding: the loser of the create merges into the other writer's copy. Recovery after a
uniqueness race is unchanged. It still returns the winner with the loser's evidence added and adds no
grounding (`DrivineDuplicateGroundingIntegrationTest`).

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
