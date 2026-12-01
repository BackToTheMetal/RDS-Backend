# MPS Persistence Testbed server review

The server provides one editing protocol over four database experiments. Java hosts the browser editor and Database Inspector on separate loopback ports. The desktop MPS plugin shares the browser's working copy and publishes explicitly. The server’s strongest foundations are stable MPS identities, immutable committed history, and transaction-level capture of storage changes. The main redesign is to separate those foundations from the request and job lifecycles.

## How the original server worked

```mermaid
flowchart LR
    Clients[Browser editor and MPS plugin] --> Editor[Editor HTTP listener]
    Inspect[Database Inspector] --> Inspector[Inspector HTTP listener]
    Editor --> API[API routes]
    Inspector --> API
    API --> Workspace[Workspace with drafts and workloads]
    API --> Adapter[Inspection adapter]
    Workspace --> Agreement[Headless Agreement project]
    Workspace --> Store[Revision store]
    Agreement --> MPS[Working and historical MPS models]
    Store --> Engine[(PostgreSQL or Dolt)]
    Adapter --> Engine
```

Each process chose one profile from `experiments.json`. Startup applied that profile's migrations and loaded the compiled Agreement and Formula languages for editor requests. The database inspector could run independently. The REST server bundled both browser applications. The server and desktop plugin share the `Wire` records used by the editing protocol. [Profiles](../experiments.json) · [REST reference](../reports/rest-api.html) · [Wire records](../shared/src/testbed/shared/Wire.java)

The working copy loaded the complete branch head into a real MPS model with a stable model reference. An edit supplied an epoch, a revision, and a batch ID. The server applied the batch in order, retained touched roots for rollback, and emitted normalized edits to the polling feed. A publish checked the branch head, wrote a storage commit, and then advanced the draft. A branch or commit root list read immutable metadata. Historical root and node detail requests both hydrated a complete revision through the workspace cache. [Model codec](../shared/src/testbed/shared/NodeCodec.java) · [MPS language adapter](../server/src/testbed/server/AgreementEditing.java) · [Draft edit journal](../server/src/testbed/server/Draft.java)

| REST resource | Responsibility |
| --- | --- |
| `/api/repositories/{repoId}/branches` | List branches and fork from a commit. On a specific branch, read history and committed head roots, delete the branch, or merge where the profile supports it. |
| `/api/repositories/{repoId}/commits/{commitId}` | Read immutable commit metadata, root summaries, root trees, and node details. |
| `/api/repositories/{repoId}/branches/{branchId}/working-copy` | Read draft status, roots, nodes, reference targets, and snapshots. Poll revisions and submit edits, publish, or discard. |
| `/api/experiments` | Discover the editor and inspector origins, initialize or reset the database, and start or poll generated workloads through its subresources. |
| `/api/tables` and `/api/recordings` | Browse storage rows and keys. Start and stop capture, then inspect recorded changes and counts. |

### Storage and inspection

| Profile | Revision and payload representation | Merge behavior in the original server |
| --- | --- | --- |
| PostgreSQL | Application commit and branch rows. A root delta points to a SHA-256-addressed JSONB tree. | History and forks. |
| PostgreSQL Blocks | Application commits with first-parent deltas for root metadata and content-addressed node blocks. | Three-way block comparison and structural validation of the candidate, with two parents recorded. |
| Dolt | Native Dolt revisions and one JSON row per root. | Native row merge could publish immediately. |
| Dolt Blocks | Native Dolt revisions with root metadata and keyed node blocks. | Staged native merge followed by structural validation and publication. |

PostgreSQL resolves visible deltas through the first-parent chain. Both PostgreSQL profiles use immutable root catalogs so that paged listings can reuse metadata across commits. Dolt reads a native commit with `AS OF` and exposes native commit ancestry. Block profiles share a packer that preserves suitable anchors and sparse sibling order keys. Older block revisions can still load detached property values. [PostgreSQL adapter](../server/src/testbed/server/PostgresStore.java) · [Dolt adapter](../server/src/testbed/server/DoltStore.java) · [Block layout](../server/src/testbed/server/BlockLayout.java) · [Root catalog migration](../server/resources/migrations/V005__root_catalogs.sql)

PostgreSQL records row changes in the transaction that produced them. A coordinator row sets the recording boundary. Dolt stores the selected branch and start and stop hashes, then derives row changes from successive first-parent revisions. The two recording models answer different questions, which matters when interpreting the experiment's counts and transaction identifiers. [PostgreSQL recording migration](../server/resources/migrations/V002__recording.sql) · [Dolt inspector](../server/src/testbed/server/DoltInspector.java)

## Review findings

The priorities reflect data correctness and failure behavior in the local testbed. The findings describe the original code. Source links point to the corresponding implementation after the rewrite.

| Priority | Finding and impact | Redesign response |
| --- | --- | --- |
| High | **A whole-root Dolt merge could create an unopenable model.** Independent row changes can carry the same MPS node ID in two different trees. Dolt can merge the rows successfully, then model hydration rejects the duplicate ID. | Stage the candidate, check model-wide identity, and roll back a rejected merge before moving the target head. [Dolt merge](../server/src/testbed/server/DoltStore.java) |
| High | **PostgreSQL reset and publication could acquire shared resources in opposite orders.** A publisher could hold a branch row before requesting the recording coordinator. Reset could hold the coordinator before cascading into that branch row. With independent database clients this creates a possible deadlock. | Acquire the recording coordinator at the start of repository writes so both paths follow the same order. [PostgreSQL transactions](../server/src/testbed/server/Database.java) |
| High | **An open draft could stay on a stale head.** A cached draft reused its original base indefinitely. The storage compare-and-set prevented a stale publication, but a client could accumulate further edits before seeing the conflict. | Refresh clean drafts on head changes. Keep dirty drafts available for export and reject new writes against their stale base. [Working copies](../server/src/testbed/server/WorkingCopies.java) |
| Medium | **One workspace monitor coupled independent branches and workloads.** Slow store calls and the full bulk-root generation loop could delay unrelated draft operations. A historical tree request could also hydrate every root under the same monitor. | Use branch-local coordination and a separate historical node-view cache. Read individual committed roots in the adapter. Stage bulk roots outside the shared draft. [Workspace](../server/src/testbed/server/Workspace.java) · [Workloads](../server/src/testbed/server/Workloads.java) |
| Medium | **Retry and workload state could grow throughout a process lifetime.** Draft requests and responses stayed in the receipt map for every accepted ID. The single worker used an unbounded queue and retained all job statuses. | Give receipts, job admission, and finished jobs explicit count limits. [Draft](../server/src/testbed/server/Draft.java) · [Workloads](../server/src/testbed/server/Workloads.java) |
| Medium | **PostgreSQL Blocks lacked indexes for reverse payload lookups.** When resetting a database after generating 5,000 roots, the clear request exceeded the acceptance client's 120-second timeout while PostgreSQL was committing. Deferred foreign-key checks had no index on the referenced payload hashes in the child tables. | Index the block version and legacy property references. The reset of the same fixture completed in about 36 seconds after the migration. [Index migration](../server/resources/migrations/V008__index_block_payload_references.sql) |
| Medium | **Request dispatch and validation were interleaved.** Path positions, HTTP methods, DTO parsing, and operation calls shared one `Api` class. A missing primitive revision could deserialize as zero. | Declare method and path pairs per listener and require the fields used for concurrency checks. [Editor routes](../server/src/testbed/server/EditorRoutes.java) · [Inspector routes](../server/src/testbed/server/InspectorRoutes.java) |

## Boundaries for future deployment

Working copies, feed entries, and retry receipts are process-local. A restart recovers committed history and creates fresh drafts. Multiple editor processes require durable shared draft ownership and a recovery protocol. Draft snapshots and model-aware historical node queries still scale with the full MPS model. The Dolt inspector can materialize recorded events when deriving history, so large recordings remain a separate scaling concern. The comparison should measure these costs per profile before drawing performance conclusions. [Working copies](../server/src/testbed/server/WorkingCopies.java) · [Committed views](../server/src/testbed/server/CommittedViews.java) · [Dolt inspector](../server/src/testbed/server/DoltInspector.java)

Merge validates storage and structural identity. It takes additional model validation to check language constraints, scope semantics, and whether the merged Agreement project generates successfully. That validation would need to run on the same candidate that is published. The loopback API treats its clients as trusted, including the experiment reset operation. Any shared deployment needs an explicit identity and permission model for reads, writes, merges, and reset. [MPS language adapter](../server/src/testbed/server/AgreementEditing.java) · [Editor routes](../server/src/testbed/server/EditorRoutes.java)

[High-level server design](server-design.md)
