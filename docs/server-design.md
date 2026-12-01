# MPS Persistence Testbed server design

The server is a local Java application that compares four persistence layouts behind one browser and desktop MPS contract. It keeps committed history in the selected database and hosts one shared, in-memory working copy per open branch. The design makes branch editing, immutable reads, generated workloads, and inspection independent at the application boundary.

## Components

```mermaid
flowchart LR
    Clients[Browser editor and MPS plugin] --> Editor[Editor routes]
    Browser[Database Inspector] --> Inspector[Inspector routes]
    Editor --> Workspace[Workspace service]
    Workspace --> Working[Working copies]
    Workspace --> History[Committed model views]
    Workspace --> Jobs[Workload worker]
    Jobs --> Working
    Workspace --> Store[Revision store]
    Working --> Store
    Jobs --> Store
    History --> Store
    Working --> MPS[Agreement runtime]
    History --> MPS
    Jobs --> MPS
    Inspector --> Inspection[Inspection adapter]
    Store --> Database[(PostgreSQL or Dolt)]
    Inspection --> Database
```

| Component | Responsibility |
| --- | --- |
| `Main`, `StorageBackends` | Select a profile, migrate its database, and manage the HTTP servers and MPS runtime. Inspector mode can start without MPS. |
| `HttpApp`, `Routes`, `EditorRoutes`, `InspectorRoutes` | Decode and validate HTTP input, dispatch explicit method and path pairs, serve bundled assets, and translate failures to the existing JSON error shape. |
| `Workspace` | Resolve branch and commit queries, enforce the publish and merge preconditions, and coordinate setup and reset. |
| `WorkingCopies`, `Draft` | Open and serialize access to a branch's MPS model. Own its epoch, revision, edit journal, changes feed, and retry receipts. |
| `CommittedViews`, `AgreementRuntime`, `AgreementEditing` | Resolve committed node details in an isolated MPS model and apply language-aware operations. Cross-root references use the same model identity as the working copy. |
| `Workloads`, `AgreementSamples` | Generate roots and commit sequences, with bounded job admission and observable progress. |
| `Store`, `Inspection` | Provide revision operations and inspection operations. PostgreSQL and Dolt own their schemas, transactions, and historical queries. |

## Server class diagram

A filled diamond marks lifecycle ownership. A dashed line with a hollow triangle points to an implemented interface. [Mermaid relationship notation](https://mermaid.js.org/syntax/classDiagram.html#defining-relationships)

### Startup and HTTP

```mermaid
classDiagram
    direction TB
    class Handler["HttpApp.Handler"] {
        <<interface>>
        +handle(request)
    }
    class Store {
        <<interface>>
    }
    class Inspection {
        <<interface>>
    }

    Main ..> ExperimentCatalog : loads profiles
    Main ..> StorageBackends : opens selected backend
    Main ..> HttpApp : starts listeners
    Main ..> Workspace : creates for the editor
    Main ..> EditorRoutes : configures editor
    Main ..> InspectorRoutes : configures inspector
    HttpApp ..> Handler : dispatches requests
    Handler <|.. Routes
    EditorRoutes ..> Routes : registers routes
    InspectorRoutes ..> Routes : registers routes
    EditorRoutes ..> Workspace : delegates editor requests
    InspectorRoutes ..> Inspection : delegates inspector requests
    Workspace --> Store : reads and publishes revisions
```

### Working copies and MPS models

```mermaid
classDiagram
    direction TB
    class Workspace {
        edit()
        publish()
        merge()
    }
    class WorkingCopies {
        onBranch()
        reset()
    }
    class BranchSession["WorkingCopies.BranchSession"] {
        checkout()
        reload()
    }
    class Draft {
        -String epoch
        -long revision
        -String head
        accept()
        snapshot()
    }
    class Store {
        <<interface>>
    }

    Workspace *-- WorkingCopies
    Workspace *-- CommittedViews
    Workspace *-- Workloads
    Workspace *-- AgreementEditing
    Workspace *-- AgreementSamples
    Workloads --> WorkingCopies : reserves a branch
    Workloads --> AgreementSamples : generates roots
    WorkingCopies --> Store : loads branch snapshots
    CommittedViews --> Store : loads historical snapshots
    WorkingCopies *-- "0..*" BranchSession
    BranchSession *-- "0..1" Draft
    Draft ..> AgreementEditing : validates edits
    AgreementSamples --> AgreementEditing : validates samples
    AgreementEditing --> AgreementRuntime : uses language metadata
    AgreementRuntime ..> RevisionModel : creates
    Draft "0..1" *-- "1" RevisionModel : owns
    CommittedViews "0..1" --> "0..2" RevisionModel : caches
    RevisionModel *-- MemoryModel
```

### Storage and inspection

```mermaid
classDiagram
    direction TB
    class Services["StorageBackends.Services"] {
        <<record>>
    }
    class Store {
        <<interface>>
        +root()
        +snapshot()
        +publish()
        +merge()
    }
    class Inspection {
        <<interface>>
        +rows()
        +start()
        +stop()
        +events()
    }

    StorageBackends ..> Services : creates
    Services --> Store
    Services --> Inspection
    Store <|.. PostgresStore
    Store <|.. DoltStore
    Inspection <|.. Inspector
    Inspection <|.. DoltInspector
    PostgresStore --> Database
    Inspector --> Database
    DoltStore --> DoltDatabase
    DoltInspector --> DoltDatabase
    PostgresStore --> "0..1" PostgresBlockStore : delegates block operations
    DoltStore --> "0..1" DoltBlockStore : delegates block operations
    PostgresBlockStore *-- BlockLayout
    DoltBlockStore *-- BlockLayout
```

`Inspector` uses PostgreSQL. Each engine shares its database adapter between the revision store and inspector. Both block adapters use `BlockLayout` for node packing and reconstruction.

## Read and write paths

**Committed reads.** Resolve a branch to a commit once when a request names a branch. The store pages root metadata and fetches an individual immutable root directly. Historical node details still need an MPS model for language constraints and cross-root resolution. A two-entry cache owns those models. The desktop working-copy snapshot includes every root and a state token captured under the branch lock.

**Editing and publication.** A command presents the draft epoch and revision. For `allowRebase` batches with default MPS property access, the draft checks each affected root against the client's revision, captures its tree, and prepares the patch outside the branch and MPS locks. Finalization rechecks the epoch, head, and root versions before applying all changes and recording one ordered result. Batches that depend on broader MPS rules use the exact-revision path. Retrying a retained batch ID with the same request returns its original result. Publication checks the expected branch head in the storage transaction and advances the in-memory draft after publication. If an external commit advances the head, a clean draft reloads with a new epoch. A dirty draft remains readable with its original head so users can recover their edits before discarding it.

**Concurrency.** Independent root patches can be prepared in parallel. The branch lock orders application, edit logging, and change-feed updates. A lifecycle lock lets reset and shutdown coordinate with the workspace. JDBC work occurs outside MPS model access. The MPS runtime serializes writes to its models. PostgreSQL repository writes take the recording coordinator lock before branch row locks. Dolt adapters use the database-level writer lock.

**Workloads.** One worker runs queued jobs. A job reserves its branch and exposes progress independently. Bulk root generation stages detached roots in memory, preparing them in chunks before one publication. The next working-copy read opens the new head with a new epoch. Generated commit sequences publish one batch at a time, retaining completed commits if a later batch fails.

**Merge.** The application requires a clean target draft and verifies the caller's target and source heads. PostgreSQL compares root versions or block rows against a common ancestor and writes deltas relative to the target. Dolt stages its native merge and reads conflict details from its system tables. The adapters validate the candidate before publishing a two-parent commit. The Merge Editor receives the changed roots from the backend and requests node details for the selected root using immutable revision IDs. If a conflict blocks publication, those revisions are the base, source, and unchanged target heads.

## Compatibility and operating boundaries

- The server uses the existing URLs, request and response records, native model identities, and historical block formats. The editor and inspector use their configured loopback origins. An additive PostgreSQL Blocks migration indexes references to payload hashes for reset operations.
- The working copy and its retry receipts live in one editor process for each experiment. Restart and discard issue a new epoch. Each draft retains the latest 256 accepted batch receipts and up to 256 change-feed entries. A client with a gap reloads its snapshot.
- The workload worker supports one running job and eight queued jobs. The latest 256 finished jobs remain queryable within the process. Busy branches reject competing mutations with HTTP 423.
- Working copies and historical node details still materialize full MPS models. The HTTP body limit is 32 MB. A busy listener may reject requests with HTTP 503. The server assumes trusted local clients and dedicated experiment databases.

## Implementation and acceptance

1. Keep HTTP payloads and database versioning in place while replacing the routing and application services.
2. Move single-root reads into each storage adapter. Retain the full checkout for model-aware queries.
3. Introduce branch ownership and bounded job execution, then verify edit rollback, retries, stale heads, workload publication, and reset against the public API.
4. Run the existing PostgreSQL, Dolt, block-layout, and recording checks against disposable databases. Verify history across a process restart and exercise the MPS plugin on its pinned SDK.

## Verification results

The server and plugin built with the pinned MPS 2026.1.2 SDK. Verification used disposable PostgreSQL 14.22 and Dolt 2.7.4 databases.

- Both PostgreSQL profiles passed the REST and restart suites. Each generated 5,000 roots in one commit, paged all 5,004 roots, published a sequence of edits, and reset the database and recordings after restart. [PostgreSQL REST suite](../tests/acceptance.mjs)
- Whole-root Dolt passed the REST and restart suite, including rejection of a merge that would duplicate a node across two roots. Dolt Blocks passed an HTTP check for scoped root reads, fork, merge, recording, bulk publication, and restart. [Dolt REST suite](../tests/dolt-acceptance.mjs)
- Both block adapters passed the storage fixtures, including legacy property reads, deleted-root history, and merge behavior. The PostgreSQL checks also verified recording boundaries, stale draft recovery, and access to an independent branch during a blocked publication. [PostgreSQL Blocks](../tests/PostgresBlocksCheck.java) · [Dolt Blocks](../tests/DoltBlocksCheck.java) · [Recording boundaries](../tests/RecordingBoundary.java) · [Workspace isolation](../tests/WorkspaceIsolation.java)
- The native MPS plugin opened and edited a Plan, retried an accepted batch, applied an incoming edit, published, and reopened the committed model after server restart. [Native MPS check](../tests/NativeMpsCheck.java)
