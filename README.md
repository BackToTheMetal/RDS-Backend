# MPS Persistence Testbed

The Node Editor, Merge Editor, Database Inspector, and JetBrains MPS plugin support four local experiments. Each experiment runs its own Java REST server and database. The browser and desktop MPS edit the selected branch’s shared working copy and publish it with **Commit**.

[Technical review of the original server](docs/server-review.md) · [Server design and implementation](docs/server-design.md)

| Experiment | Node Editor | Merge Editor | Database Inspector |
| --- | --- | --- | --- |
| PostgreSQL | [Port 8080](http://127.0.0.1:8080/) | [Open](http://127.0.0.1:8080/merge.html) | [Port 8081](http://127.0.0.1:8081/) |
| Dolt | [Port 8090](http://127.0.0.1:8090/) | [Open](http://127.0.0.1:8090/merge.html) | [Port 8091](http://127.0.0.1:8091/) |
| Dolt Blocks | [Port 8100](http://127.0.0.1:8100/) | [Open](http://127.0.0.1:8100/merge.html) | [Port 8101](http://127.0.0.1:8101/) |
| PostgreSQL Blocks | [Port 8110](http://127.0.0.1:8110/) | [Open](http://127.0.0.1:8110/merge.html) | [Port 8111](http://127.0.0.1:8111/) |

Use **Experiment** in the web applications to switch databases. Repositories, drafts, workloads, and recordings belong to their experiment.

## Start locally on Windows

1. Install **JetBrains MPS 2026.1.2**, build **261.27258.1085**. The build scripts use its bundled Java. Set `MPS_HOME` if it lives outside `C:\Program Files\JetBrains\MPS 2026.1.2`.
2. Put the Agreement project and `formulaLanguage` next to each other under your samples directory. The default Agreement path is `C:\Work\MPSSamples\agreement`. Run the build steps from this checkout in PowerShell 7.

   ```powershell
   .\scripts\prepare-agreement.ps1 -Source C:\Work\MPSSamples\agreement
   $env:AGREEMENT_HOME = (Resolve-Path .\build\samples\agreement).Path
   .\scripts\build.ps1
   .\scripts\start.ps1 probe
   ```

   `prepare-agreement.ps1` copies the projects to `build\samples`, then uses the pinned MPS Ant tools to generate and compile Agreement, its framework and sandbox, Formula Language, and the Formula runtime. The Agreement declarations accessory model is loaded from that copy. `probe` creates and reloads the Regular and LowPay sample plans, including their references. If you already have a matching compiled project, set `AGREEMENT_HOME` to that directory.
3. Use a dedicated PostgreSQL database. With Docker, for example, run the following once to start a local database.

   ```powershell
   docker run -d --name mps-testbed-postgres -p 127.0.0.1:5432:5432 -e POSTGRES_DB=mps_testbed -e POSTGRES_PASSWORD=testbed-local postgres:16
   ```

4. Set the connection and run both applications. Startup applies the versioned SQL migrations in the `mpslab` schema. The JDBC role needs permission to create the schema on first startup.

   ```powershell
   $env:TESTBED_PG_URL = 'jdbc:postgresql://127.0.0.1:5432/mps_testbed'
   $env:TESTBED_PG_USER = 'postgres'
   $env:TESTBED_PG_PASSWORD = 'testbed-local'
   .\scripts\start.ps1 -Experiment postgres
   ```

5. With Dolt 2.7.4 available on `PATH` or set in `DOLT_EXECUTABLE`, start the Dolt SQL server and the whole-root backend in another PowerShell session.

   ```powershell
   $env:AGREEMENT_HOME = (Resolve-Path .\build\samples\agreement).Path
   .\scripts\start-dolt.ps1
   .\scripts\start.ps1 -Experiment dolt
   ```

   The starter uses loopback port 3307 and stores data under `build\dolt\data`. Set `TESTBED_DOLT_URL` for a different JDBC server URL. The defaults are database `mps_dolt` and user `root` with an empty password. `TESTBED_DOLT_DATABASE`, `TESTBED_DOLT_USER`, and `TESTBED_DOLT_PASSWORD` override them. The JDBC user needs permission to create the dedicated database and recreate it on reset.
6. Start the block-backed experiment in another PowerShell session. It uses the same Dolt SQL server with a dedicated `mps_dolt_blocks` database. Override that name with `TESTBED_DOLT_BLOCKS_DATABASE`. The block packing target defaults to 1,024 serialized UTF-8 bytes and can be set with `TESTBED_DOLT_BLOCK_BYTES`.

   ```powershell
   $env:AGREEMENT_HOME = (Resolve-Path .\build\samples\agreement).Path
   .\scripts\start.ps1 -Experiment dolt-blocks
   ```

7. Create a separate PostgreSQL database named `mps_testbed_blocks` on the local server. The block profile uses `TESTBED_PG_BLOCKS_URL` and a default packing target of 1,024 serialized UTF-8 bytes. Use `TESTBED_PG_BLOCK_BYTES` to change the target. The same `TESTBED_PG_USER` and `TESTBED_PG_PASSWORD` apply unless you set `TESTBED_PG_BLOCKS_USER` and `TESTBED_PG_BLOCKS_PASSWORD`.

   ```powershell
   $env:AGREEMENT_HOME = (Resolve-Path .\build\samples\agreement).Path
   $env:TESTBED_PG_BLOCKS_URL = 'jdbc:postgresql://127.0.0.1:5432/mps_testbed_blocks'
   .\scripts\start.ps1 -Experiment postgres-blocks
   ```

8. Open each node editor and choose **Set Up Default Project**. For shared port changes, edit the profiles in `experiments.json` and restart the backends. `TESTBED_EXPERIMENTS_FILE` selects an alternate profile file. `TESTBED_EDITOR_PORT` and `TESTBED_INSPECTOR_PORT` override the current process’s ports for isolated runs. The `editor` and `inspector` mode arguments launch the applications independently. Run one editor backend per database to share one draft per branch.

The launcher resolves PostgreSQL JDBC 42.7.13, MySQL Connector/J 9.7.0, HikariCP 7.1.0, and SLF4J API 2.0.17 from the local build, Gradle cache, or Maven Central. For offline use, set `TESTBED_JDBC_JAR`, `TESTBED_DOLT_JDBC_JAR`, `TESTBED_HIKARICP_JAR`, and `TESTBED_SLF4J_JAR` to local copies. After changing source, run `build.ps1` and restart the relevant server.

Each server process pools up to 32 JDBC connections for its experiment. The editor and inspector share that pool when they run in one process. Each HTTP listener accepts up to 128 concurrent API requests, which borrow and return connections as needed. Set `TESTBED_DB_POOL_SIZE` and `TESTBED_HTTP_MAX_REQUESTS` to positive integers before starting the server to override these defaults. A listener returns HTTP 503 when all request slots are occupied or a request waits five seconds for a database connection. When several server processes use one database engine, budget their combined pools against that engine's connection limit.

## Connect desktop MPS

1. In MPS 2026.1.2, open **Settings → Plugins → Install Plugin from Disk** and select `build\distributions\persistence-testbed-mps.zip`. Restart MPS when prompted.
2. Open the built Agreement project identified by `AGREEMENT_HOME`. It supplies the same language modules, editors, and accessory model the backend uses.
3. Open **View → Tool Windows → Persistence Testbed**. Choose an **Experiment**, repository, and branch, then select **Load working copy**. Select a root and choose **Open root** to use the native Agreement editor. **Backend URL** and **Browse backend** let you connect to a custom server.
4. Edit in either client. Desktop MPS sends one ordered edit batch per MPS command. The desktop plugin and browser poll for remote changes. The plugin shows both the shared draft’s edit count and any unsent local edits. **Commit** flushes queued batches, then checks the working-copy revision and branch head before publishing.

The plugin retries the same batch ID and request after a connection failure. A conflicting batch stays queued. **Export pending** saves the checkpoint, sent requests, and queued operations as JSON for recovery. After exporting, **Reload server draft** replaces the local model with the server version. **Disconnect** also works if the branch was deleted. Pending drafts and the retry ledger are process-local. Export unsent edits before closing MPS if you need them after restart.

To recover an uncertain send, compare the export with the current draft and retry the exported `sent` request as-is. The backend retains the latest 256 accepted batch receipts in each draft and returns the original result for a retained request. After a revision conflict or a reset, review the exported operations against the latest draft and reapply the intended changes.

## Run experiments

- **Generate Roots** copies the sample plans with fresh node IDs and remaps references within each copied tree. The default is 5,000 roots in one commit.
- **Generate Commits** reports progress and accepts an optional integer seed. It creates the requested number of effective edits per commit and spreads them over different roots when enough roots exist.
- Branches point to commits. **Create Branch** starts from the selected historical commit or the current head. The browser asks how to handle pending changes when switching branches, deleting a branch, or starting a workload.
- **Start Recording** captures row changes that commit while the recording applies. **Stop Recording** opens the recorded rows. Select a session under **Recordings**, then choose a schema table. The grid shows captured changes alongside current rows untouched during that recording. Rows use primary-key order by default. Click a column header to sort the grid. Sorting uses the captured new value for updates and the original value for deletes. Updated cells show both values. Select **Changed** to see inserts, updates, and deletes together, or **Live rows** to see current data. Click a foreign-key value to open the matching row, then use **Show all rows** to browse its table. Events with the same sort value and key display in trigger order. Rolled-back changes are absent from the recording.
- **Clear Database** removes the selected experiment’s repository data, drafts, edit log, and all recordings, including an active session.
- Select **working_copy_edit_log** under **Schema tables** to browse accepted working-copy edits across branches, including pending and discarded edits. The live view includes the submitted and applied JSON for each batch.

## Merge branches

Open **Merge Editor** from the Node Editor. Choose the branch that supplies the committed changes under **Source branch** and the branch that receives them under **Target branch**. Commit or discard any pending edits on the target before selecting **Merge Branch**.

A successful merge creates a two-parent commit. The editor shows the roots added, deleted, or modified since the target’s previous head. Select a root and node to compare properties, reference targets, containment, or the root folder. If the source is already in the target's history, the editor reports **Already merged**.

If the merge encounters a conflict, it leaves the target at its previous head. The editor lists the incoming changes and shows the common base, target, and source values for inspection. To address conflicts, make and commit the desired edits on a branch in the Node Editor, then refresh and retry the merge.

To create the conflict examples on a Dolt editor with the default Agreement project, run `node scripts/seed-merge-conflict-examples.mjs http://127.0.0.1:8090`. The script creates separate source and target branches for a plan rename, an Event type reference, and a Value child deletion versus a reorder of its quantities. Open an example URL printed by the script and select **Merge Branch**.

Run `node tests/merge-acceptance.mjs http://127.0.0.1:18090` against an empty disposable editor database to check the merge API. Use the editor URL of the profile you want to verify.

## REST and storage

Compare the raw database JSON for a committed Agreement Plan across all four profiles. [Stored JSON report](reports/stored-json.html)

For `/api/repositories/{repoId}/branches/{branchId}`, append `/commits` to list history or `/roots` to browse committed head roots. `/api/repositories/{repoId}/commits/{commitId}/roots` reads an immutable commit. Both root paths accept `/{rootId}`. Use `offset` and `limit` for pages.

Under the branch’s `/working-copy` path, `GET` reads its status. `/roots`, `/nodes/{nodeId}`, and `/nodes/{nodeId}/targets?ref={featureId}` support on-demand browser views. `/snapshot` gives the desktop plugin a consistent set of trees and its starting revision. `/changes?epoch={epoch}&since={revision}` returns later batches or requests a new snapshot. Post `{id, epoch, revision, edits}` to `/edits` and `{epoch, revision, head, message}` to `/commit`. A fresh checkout gets a new epoch after discard, deletion and recreation, bulk root publication, a clean head refresh, or process restart.

Post `{epoch, revision, head, source, sourceHead, message}` to the target branch’s `/merge` path. A successful response includes `commit`, `state`, and a `report` with status `merged` or `already-merged`. The report lists root changes between its `before` and `after` commit IDs. A conflicting merge returns HTTP 409 with `error` and a `report` with status `conflicted`. Its `before` is the merge base, `after` is the source head, and `target` is the unchanged target head. The `conflicts` array identifies the affected roots and storage entries when available. `GET /api/repositories/{repoId}/merge-details/{rootId}?before={before}&after={after}` returns the changed nodes and their values. Include `target={target}` for the three-way comparison.

Set `allowRebase: true` on an edit batch to let the server accept eligible property and folder changes when their roots have stayed at the submitted revision. Each request can prepare its changes on captured root trees. The server rechecks the roots before it orders and applies the batch. The change feed lists the roots touched by each batch. A desktop client that receives an acknowledgment ahead of its local model needs to fetch and apply the intervening entries before advancing its cursor. The browser and MPS plugin use this behavior by default.

Each accepted `/edits` request appends a row to `mpslab.working_copy_edit_log` in PostgreSQL or `working_copy_edit_log` on Dolt’s `main` branch. The row includes the repository, branch, base head, working-copy epoch and revision, batch ID, timestamp, and ordered JSON arrays for the submitted and applied edits. The server writes it before acknowledging the edit and rolls back the batch if the write fails. The log survives discard, branch deletion, and restart.

On Dolt, `dolt_ignore` keeps the log out of native commits. The startup migration for an existing Dolt database records one metadata commit for this rule.

`GET /api/experiments` on either application returns the current experiment and the configured editor and inspector origins. The `Store` interface keeps storage separate from model operations. Each repository has one stable MPS model identity across its branches. Working copies and historical trees use real MPS nodes and resolve references against the loaded dependency models.

### PostgreSQL

Root payloads are content-addressed and commits record changes to root membership, folder, or tree. The application resolves the nearest row in `commit_roots` for each root along the commit’s parent chain.

Merging compares the root metadata and payload hashes at the common ancestor and both heads. A successful merge adds a second parent and reuses existing payloads when writing deltas relative to the target. Competing edits to the same root payload require the branches to agree on that payload before publication.

Both PostgreSQL profiles use immutable root catalogs. Every commit links to a catalog of root summaries through `commit_root_catalogs`. A content-only edit reuses its first parent's catalog. A root addition, deletion, or metadata edit publishes a new catalog with the commit, and a fork shares its starting commit's catalog. `root_catalog_entries` stores the display position so indexed paging works for current and historical revisions, including roots with long labels. Startup backfills existing history in first-parent order.

Each application data table has a matching `rec_` table. Captured events are append-only between resets. A PostgreSQL statement trigger holds a shared lock for the transaction, while Start, Stop, and Clear Database take an exclusive lock on the same coordinator row. Row triggers write events in the data transaction. [PostgreSQL locking](https://www.postgresql.org/docs/14/explicit-locking.html) · [PostgreSQL trigger behavior](https://www.postgresql.org/docs/14/trigger-definition.html)

### Dolt

| PostgreSQL schema | Dolt experiment |
| --- | --- |
| `repositories` | `repositories` stores the demo model identity. |
| `branches` | `dolt_branches` exposes native branch names and head hashes. |
| `commits` | `dolt_commits` exposes commit metadata and `dolt_commit_ancestors` exposes parent edges. |
| `commit_roots` and `root_versions` | `roots` stores one row per root, including its JSON tree. `AS OF` reads the table at a native commit hash. |

The server stages the native Dolt merge, reads any conflicts from Dolt’s system tables, and checks node identities across the candidate's roots before publishing. [Dolt SQL procedures](https://www.dolthub.com/docs/sql-reference/version-control/dolt-sql-procedures/) · [Dolt conflict tables](https://www.dolthub.com/docs/sql-reference/version-control/dolt-system-tables/#dolt_conflicts)

The inspector’s **Branch** selector controls live root rows and new recordings. Dolt records the start and stop hashes in the ignored `testbed_recordings` table. It shows native diffs between successive commits on the selected branch’s first-parent history, including changes introduced by a merge. Stopping a session retains its final revision with a tag. Recorded row events use the native commit hash. [Dolt SQL functions](https://www.dolthub.com/docs/sql-reference/version-control/dolt-sql-functions/)

Run the Dolt acceptance check against a disposable Dolt backend on ports 18090 and 18091. Set `TESTBED_DOLT_DATABASE` to a dedicated test name. The first command resets it and exercises history, merging, and recording. Restart that backend before running the second command.

```powershell
node .\tests\dolt-acceptance.mjs --reset-disposable-database
node .\tests\dolt-acceptance.mjs --verify-restart-and-clear
```

### Dolt Blocks

`roots` stores root metadata. Each `node_blocks` row contains records keyed by node ID and uses its first node in tree order as its ID. Each record carries its parent ID, containment role, and sibling order key.

The planner keeps fitting subtrees together. For larger subtrees, it packs consecutive records in tree order and retains surviving anchors on edits. A node record above the packing target gets a block of its own with all properties inline. The target applies when writing a root. Revisions and merges can still reference blocks written with an earlier target. Sparse sibling order keys let an insertion reuse the existing keys. Commit writes all changes in one native Dolt revision.

Historical reads reconstruct the tree from the blocks at one Dolt commit hash. Existing branches with the old schema receive a schema commit that removes the redundant location table. Forks from those historical commits receive the same upgrade while preserving their starting tree. Older revisions with separate property lists can still load them. Publishing an edit to one of those roots stores its properties inline in the new revision. Merge stages the native result, validates containment and node IDs from the blocks, then publishes a two-parent commit. [Subtree packing examples](reports/node-blocks.html)

Run the storage and merge checks against a fresh disposable database on the local Dolt server. The check prints block IDs and serialized payload bytes for the three edits.

```powershell
.\scripts\check-dolt-blocks.ps1
```

### PostgreSQL Blocks

This profile uses the same subtree packer as Dolt Blocks, including a dedicated inline block for an oversized node. `commit_blocks` identifies each block by its repository, root, and first node and maps it to a payload hash at a commit. `block_versions` stores the immutable SHA-256-addressed payloads. `commit_roots` records changes to root metadata. Older databases with detached property lists retain those lists and their historical value links.

The branch head points to a row in `commits`. Root summaries come from its catalog. The nearest delta for each block on the first-parent chain supplies its payload. A merge compares both branch snapshots with their common ancestor, combines independent block changes, and validates containment and node IDs from the merged blocks. It records both parents and writes its deltas relative to the target's previous head. Competing versions of the same block or an inconsistent merged tree return HTTP 409.

The inspector records writes to the version and delta tables using PostgreSQL row triggers. The block profile's database has its own recording sessions and **Clear Database** scope. To run the storage check, set `TESTBED_PG_BLOCKS_TEST_URL` to an empty disposable database and set the PostgreSQL credentials. Set `TESTBED_PG_BLOCKS_LEGACY_TEST_URL` to a separate fresh database to also check the migration with old property references.

```powershell
.\scripts\check-postgres-blocks.ps1
```

## Verify against PostgreSQL

Use a disposable database. The acceptance run clears the experiment’s application rows.

```powershell
.\scripts\check-recording.ps1
node .\tests\acceptance.mjs --reset-disposable-database
```

Restart the backend against the same database, then check reload, removal of recordings during reset, and reinitialization.

```powershell
node .\tests\acceptance.mjs --verify-restart
```

Run `.\scripts\check-workspace.ps1` against a separate, empty disposable PostgreSQL database to check branch isolation, stale draft recovery, and recording lock order. It uses the compiled Agreement project.

Set `TESTBED_TEST_EDITOR` and `TESTBED_TEST_INSPECTOR` if the acceptance run uses alternate URLs. To verify desktop synchronization interactively, load the default branch in both clients. Start a recording and rename a plan, retarget an Event’s type, and add and remove a child in desktop MPS. Check each change in the browser. Edit a node in the browser and confirm it appears in the active MPS editor. Commit from MPS, stop the recording, and find the inserted row under the `commits` schema table. Restart the backend and reconnect to confirm that the committed state reloads.

On a freshly set up default project, `scripts\check-native.ps1` exercises the desktop plugin in the pinned MPS IDE test environment and publishes a test commit. Pass `-Backend` for a different editor URL. After that test and a backend restart, use `-Reload` to verify the native editor against the committed revisions. `-WatchBrowser` prints a plan name to enter in the browser and checks that it appears exactly once in the already-open native editor.
