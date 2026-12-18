# Logging DFS consistency

Feature logging gives the same values on every shard under `dfs_query_then_fetch`. A feature that depends on term or collection statistics (df, idf, BM25 scores) is computed from the global statistics, not from the statistics of the shard that holds the hit.

## How it works

The fetch phase builds its own Weights. `LoggingFetchSubPhase.getProcessor` collects the `RankerQuery` of every log spec (named query or rescore) into one boolean query, rewrites it, and creates a single Weight with `ScoreMode.COMPLETE`. `LoggingFetchSubPhaseProcessor` then scores each hit against that Weight and writes the feature values into the `_ltrlog` field.

With more than one shard, nothing from the query phase is reused. Each phase builds its own `RankerQuery` instances on each shard, so the Weight caches in the fetch phase start empty. A search that touches a single shard is the exception: the query and fetch phases run in the same context, the fetch phase sees the same `RankerQuery` instances, and it can hit entries the query phase added to their Weight cache. Logged values do not depend on this, because a single shard's statistics are the global statistics. The values are global because each statistic-based feature reads its statistics from the `IndexSearcher` when its Weight is constructed, and under `dfs_query_then_fetch` the searcher returns the global values:

- `TermStatQuery.TermStatWeight` builds the `TermStates` and captures `TermStatistics` (docFreq, totalTermFreq) and the field doc count through `IndexSearcher.termStatistics()` and `collectionStatistics()`. `TermStatScorer` passes them to `TermStatSupplier.bumpPrecomputed(...)`, which computes df, idf, tf, ttf and tp from the captured values.
- `ScriptFeature` does the same for term statistics injected into scripts (`params.termStats`), in its Weight constructor.
- Features built on ordinary Lucene queries, such as `match`, get their statistics through the query's own Weight.

## Weight cache in RankerQuery

`RankerQuery` keeps a map from rewritten feature query and boost to Weight, which `createWeightInternal` fills. `toLoggerQuery()` and `rewrite()` hand the same map to the query they return. Queries that implement `LtrRewritableQuery` are bound to one Weight's feature vector supplier, so they bypass the cache. The boost is part of the key because a Weight depends on the boost it was created with.

## Removed designs

Earlier versions of this change tried other approaches. None is in the code.

- Priming the statistics by hand in `LoggingFetchSubPhase` before creating the Weight. Capturing them at Weight construction made this unnecessary.
- A ThreadLocal that carried the query phase's Weight cache into fetch. With more than one shard the fetch phase does not see the query phase's `RankerQuery` instances, so the cache it carried was empty. Logged values were the same with the ThreadLocal disabled, on one node and on a three-node cluster.
- Computing feature values in the query phase, caching them per document and rendering them in fetch. Logged values then came from boosted query-phase scores, and cache hits skipped scorers that emit extra logging (`LoggingIT.testLog` and `testLogExtraLogging` failed). The per-document `featureScoreCache` is opt-in again, and logging does not use it.

## Fixes made along the way

- `TermStatSupplier.entrySet()` returned the df list for every key. It now returns the list for the requested key (idf, tf, ttf or tp).
- `TermStatQuery.TermStatWeight.extractTerms(...)` now adds all query terms to the output set.
- `TermStatQuery.toString(String)` is implemented.

## Tests

`LoggingDfsConsistencyIT` indexes documents so that the document frequency of one term differs between two shards, searches for one hit on each shard with `dfs_query_then_fetch`, and checks that the logged value is the same for both. It covers a script feature and a `match` feature, each logged through a named query and through a rescore only.

`LoggingDfsMultiNodeIT` runs the same checks over REST on a three-node cluster whose two shards are on different nodes. For the script feature it also checks that the logged df equals the global df. It runs in the `integTestMultiNode` task, not in `integTest`.

`TermStatQueryTests` and `TermStatSupplierTests` cover expression behavior, empty terms, matched and unique term counts, `extractTerms`, `toString`, and the `entrySet()` mapping.

## Developer notes

- Read term and collection statistics in the Weight constructor, as `TermStatWeight` and `ScriptFeature` do, when adding a feature type that uses them.
- Logging does not rely on state carried from the query phase to the fetch phase. With more than one shard, fetch works on different query instances, so state kept in a static or ThreadLocal field for it to pick up will not be there.
- `TermStatWeight.isCacheable(...)` returns true, so Lucene may reuse it per leaf. Logging does not depend on that.
- To test a new statistics-based feature, copy `LoggingDfsConsistencyIT`: skew the document frequency between two shards and compare the logged value on each.
