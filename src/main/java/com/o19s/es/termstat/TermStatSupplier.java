/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */
package com.o19s.es.termstat;

import java.io.IOException;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.ReaderUtil;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.TermState;
import org.apache.lucene.index.TermStates;
import org.apache.lucene.index.TermsEnum;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.TermStatistics;
import org.apache.lucene.search.similarities.ClassicSimilarity;
import org.apache.lucene.util.IOSupplier;

import com.o19s.es.explore.StatisticsHelper;
import com.o19s.es.explore.StatisticsHelper.AggrType;

public class TermStatSupplier extends AbstractMap<String, ArrayList<Float>> {
    private final List<String> ACCEPTED_KEYS = Arrays.asList(new String[] { "df", "idf", "tf", "ttf", "tp" });
    private AggrType posAggrType = AggrType.AVG;

    private final ClassicSimilarity sim;
    private final StatisticsHelper df_stats, idf_stats, tf_stats, ttf_stats, tp_stats;

    private int matchedTermCount = 0;

    public TermStatSupplier() {
        this.sim = new ClassicSimilarity();
        this.df_stats = new StatisticsHelper();
        this.idf_stats = new StatisticsHelper();
        this.tf_stats = new StatisticsHelper();
        this.ttf_stats = new StatisticsHelper();
        this.tp_stats = new StatisticsHelper();
    }

    public void bump(
        IndexSearcher searcher,
        LeafReaderContext context,
        int docID,
        Set<Term> terms,
        ScoreMode scoreMode,
        Map<Term, TermStates> termContexts
    ) throws IOException {
        df_stats.getData().clear();
        idf_stats.getData().clear();
        tf_stats.getData().clear();
        ttf_stats.getData().clear();
        tp_stats.getData().clear();
        matchedTermCount = 0;

        PostingsEnum postingsEnum = null;
        for (Term term : terms) {
            if (docID == DocIdSetIterator.NO_MORE_DOCS) {
                break;
            }

            TermStates termStates = termContexts.get(term);

            assert termStates != null && termStates.wasBuiltFor(ReaderUtil.getTopLevelContext(context));

            IOSupplier<TermState> termStateSupplier = termStates.get(context);

            if (termStateSupplier == null || termStateSupplier.get() == null || termStates.docFreq() == 0) {
                insertZeroes(); // Zero out stats for terms we don't know about in the index
                continue;
            }
            TermState state = termStateSupplier.get();

            TermStatistics indexStats = searcher.termStatistics(term, termStates.docFreq(), termStates.totalTermFreq());

            // Collection Statistics
            df_stats.add(indexStats.docFreq());
            idf_stats.add(sim.idf(indexStats.docFreq(), searcher.collectionStatistics(term.field()).docCount()));
            ttf_stats.add(indexStats.totalTermFreq());

            // Doc specifics
            TermsEnum termsEnum = context.reader().terms(term.field()).iterator();
            termsEnum.seekExact(term.bytes(), state);
            postingsEnum = termsEnum.postings(postingsEnum, PostingsEnum.ALL);

            // Verify document is in postings
            if (postingsEnum.advance(docID) == docID) {
                matchedTermCount++;

                tf_stats.add(postingsEnum.freq());

                if (postingsEnum.freq() > 0) {
                    StatisticsHelper positions = new StatisticsHelper();
                    for (int i = 0; i < postingsEnum.freq(); i++) {
                        positions.add((float) postingsEnum.nextPosition() + 1);
                    }
                    // TODO: Can we return an array of arrays for the ScriptFeature injection usage?
                    tp_stats.add(positions.getAggr(posAggrType));
                } else {
                    tp_stats.add(0.0f);
                }
                // If document isn't in postings default to 0 for tf/tp
            } else {
                tf_stats.add(0.0f);
                tp_stats.add(0.0f);
            }
        }
    }

    public void bumpPrecomputed(
        LeafReaderContext context,
        int docID,
        Set<Term> terms,
        ScoreMode scoreMode,
        Map<Term, TermStates> termContexts,
        Map<Term, TermStatistics> termStatisticsMap,
        Map<String, Long> fieldDocCounts
    ) throws IOException {
        df_stats.getData().clear();
        idf_stats.getData().clear();
        tf_stats.getData().clear();
        ttf_stats.getData().clear();
        tp_stats.getData().clear();
        matchedTermCount = 0;

        PostingsEnum postingsEnum = null;
        for (Term term : terms) {
            if (docID == DocIdSetIterator.NO_MORE_DOCS) {
                break;
            }

            TermStates termStates = termContexts.get(term);
            if (termStates == null || !termStates.wasBuiltFor(ReaderUtil.getTopLevelContext(context))) {
                insertZeroes();
                continue;
            }

            IOSupplier<TermState> termStateSupplier = termStates.get(context);
            if (termStateSupplier == null || termStateSupplier.get() == null || termStates.docFreq() == 0) {
                insertZeroes();
                continue;
            }
            TermState state = termStateSupplier.get();

            // Use precomputed DFS-aggregated term and collection statistics
            TermStatistics ts = termStatisticsMap.get(term);
            Long docCount = fieldDocCounts.get(term.field());
            if (ts == null || docCount == null || ts.docFreq() == 0) {
                insertZeroes();
                continue;
            }

            // Collection Statistics
            df_stats.add(ts.docFreq());
            idf_stats.add(sim.idf(ts.docFreq(), docCount));
            ttf_stats.add(ts.totalTermFreq());

            // Doc specifics
            TermsEnum termsEnum = context.reader().terms(term.field()).iterator();
            termsEnum.seekExact(term.bytes(), state);
            postingsEnum = termsEnum.postings(postingsEnum, PostingsEnum.ALL);

            if (postingsEnum.advance(docID) == docID) {
                matchedTermCount++;
                tf_stats.add(postingsEnum.freq());

                if (postingsEnum.freq() > 0) {
                    StatisticsHelper positions = new StatisticsHelper();
                    for (int i = 0; i < postingsEnum.freq(); i++) {
                        positions.add((float) postingsEnum.nextPosition() + 1);
                    }
                    tp_stats.add(positions.getAggr(posAggrType));
                } else {
                    tp_stats.add(0.0f);
                }
            } else {
                tf_stats.add(0.0f);
                tp_stats.add(0.0f);
            }
        }
    }

    /**
     * Returns {@code true} if this map contains a mapping for the specified
     * stat type;
     *
     * @param statType Stat type to retrieve from the supplier
     * @return {@code true} if this map contains a mapping for the specified
     * stat type
     * @throws ClassCastException if the key is of an inappropriate type for
     *                            this map
     */
    @Override
    public boolean containsKey(Object statType) {
        return ACCEPTED_KEYS.contains(statType);
    }

    /**
     * Returns the score to which the specified featureName is mapped,
     * or {@code null} if this map contains no mapping for the featureName.
     *
     * @param statType Stat type to retrieve from the supplier
     * @return the score to which the specified stat type is mapped, or
     * {@code null} if this map contains no mapping for the key
     */
    @Override
    public ArrayList<Float> get(Object statType) {
        String key = (String) statType;

        switch (key) {
            case "df":
                return df_stats.getData();

            case "idf":
                return idf_stats.getData();

            case "tf":
                return tf_stats.getData();

            case "ttf":
                return ttf_stats.getData();

            case "tp":
                return tp_stats.getData();

            default:
                throw new IllegalArgumentException("Unsupported key requested: " + key);
        }
    }

    /**
     * Strictly speaking the only methods of this {@code Map} needed are
     * containsKey and get. The remaining methods help fix issues like
     * - deserialization of FEATURE_VECTOR parameter as a Map object
     * - keeps editors like intellij happy when debugging e.g. providing introspection into Map object.
     */

    @Override
    public Set<Entry<String, ArrayList<Float>>> entrySet() {
        return new AbstractSet<Entry<String, ArrayList<Float>>>() {
            @Override
            public Iterator<Entry<String, ArrayList<Float>>> iterator() {
                return new Iterator<Entry<String, ArrayList<Float>>>() {
                    private int index;

                    @Override
                    public boolean hasNext() {
                        return index < ACCEPTED_KEYS.size();
                    }

                    @Override
                    public Entry<String, ArrayList<Float>> next() {
                        switch (index++) {
                            case 0:
                                return new SimpleImmutableEntry<>("df", df_stats.getData());
                            case 1:
                                return new SimpleImmutableEntry<>("idf", idf_stats.getData());
                            case 2:
                                return new SimpleImmutableEntry<>("tf", tf_stats.getData());
                            case 3:
                                return new SimpleImmutableEntry<>("ttf", ttf_stats.getData());
                            case 4:
                                return new SimpleImmutableEntry<>("tp", tp_stats.getData());

                            default:
                                return null;
                        }
                    }
                };
            }

            @Override
            public int size() {
                // All stats objects will be the same size
                return idf_stats.getData().size();
            }
        };
    }

    public int getMatchedTermCount() {
        return matchedTermCount;
    }

    public void setPosAggr(AggrType type) {
        this.posAggrType = type;
    }

    private void insertZeroes() {
        df_stats.add(0.0f);
        idf_stats.add(0.0f);
        tf_stats.add(0.0f);
        ttf_stats.add(0.0f);
        tp_stats.add(0.0f);
    }
}
