# Source item attribution: counting a fact once per item

A fact extracted from a growing conversation is counted once per source item that supports it,
however many windows contain that item. Without that, an overlapping window re-extracts a fact
from messages it already saw, and the stored proposition's reinforce count and confidence rise
with each window instead of with each new piece of evidence (issue 185).

## The problem

An incremental analyzer cuts a source into windows that overlap. A fact grounded on the window
chunk id looks new in every window, because every window has a different chunk id, different
offsets, and for a growing conversation a different revision. The reviser reinforces the stored
fact each time. The window id cannot be the unit of evidence. The message can.

## Items

`IncrementalSource.itemId(index)` defaults to `"<source id>#<index>"`, where the index is the
absolute position in the source. A blank id, or one repeated inside a window, is rejected. There
is no length limit.

Facts are grounded on `WindowItems.groundingId(contextId, sourceId, itemId)`, a UUID scoped by
context, so two tenants with the same conversation id never share one. Ids never enter the prompt.

Preconditions the host must meet:

- an item's id is the same on every call and unique within its source;
- the formatter is deterministic.

## Window text

Each item is formatted alone, under a line `--- item <n> ---`, where `n` is the 1-based position
in this window. Items are joined by a blank line. `WindowItems.of(chunk)` lists
`WindowItem(id, itemId, startOffset, endOffset)` in window order. A formatter is called once per
item.

```
--- item 1 ---
Alice: I moved to Berlin last year.

--- item 2 ---
Bob: I work at Acme.
```

## Already processed

The check hashes the item grounding ids together with the window text. A recorded window is
skipped. A window whose store failed is analysed again. Equal message bodies at other positions,
or in other sources, are analysed, because their item ids differ.

## Matching

Matching applies only to a chunk from an incremental window. The `grounding` values the model
returns on a `SuggestedProposition` are compared with the label numbers of the chunk.

| Values that equal a label number | Grounding of the fact |
| --- | --- |
| one or more | the item grounding ids of those items only |
| none | the window chunk id |

Any other chunk ignores the model's `grounding`.

## Provenance of an attributed fact

An attributed fact carries one provenance entry per item:

| Field | Value |
| --- | --- |
| `locator` | `context.sourceLocator ?: ContentAddressedLocator(itemHash)` |
| `chunkId` | the item grounding id |
| `contentHash` | `itemHash`, the hash of the item's formatted text without its label |
| offsets, `sourceRevision` | null |

The fact holds no window chunk id. A window id, window offsets, or a growing conversation's
revision would make the same item look new in every window.

The replay holds while the host passes the same source locator for a source on every run. A host
that changes the locator makes the same item count again.

## Revisions

Attributed evidence carries no source revision. For an incremental run, an exact-revision query
matches a fact only through its window entries. A revisionless query matches it through its item
entries. A fact with both matches both. See [source-revisions.md](source-revisions.md).

## Duplicates in one batch

When one batch holds the same statement twice in the same context, for example once for each of
two messages, revision merges their grounding and provenance. It does not keep only the first.

## Graph edges and lookups

Graph edges and lookups by grounding see item grounding ids, written the same way window ids are
written. A lookup by window id still finds older facts and fallback facts. A fact saved before the
upgrade and reinforced after it holds both kinds of id. An attributed fact keeps no link to its
window, because the history store keeps only the end bookmark and the window hashes.

## Entities

Entities share the windowing and see the labelled text. They get no attribution, and entity
resolution keeps no growing count.

## Residual cases

- A fact attributed to different items in two windows counts twice.
- A fallback fact counts as before.
- A message body that contains a line like `--- item 3 ---` can mislead attribution. At worst
  the fact gets one extra count or one missed count.

## One-time effect

The window text and the processed-window hash change. A window in flight across the upgrade
counts once more.

## Not covered

Two reinforcements of one stored fact in a single save (issue 212), and revisions that re-confirm
unchanged facts, are separate problems.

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
