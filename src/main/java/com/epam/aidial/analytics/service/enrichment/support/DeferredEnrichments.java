package com.epam.aidial.analytics.service.enrichment.support;

import com.epam.aidial.analytics.service.query.EnrichmentJoin;
import com.epam.aidial.analytics.service.query.QueryEntityModel;
import com.epam.aidial.analytics.service.query.QueryFieldBinding;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The enrichments a row-grain read fetches for its page's keys only: each keyable enrichment the read reaches only
 * through bound input columns, on the source keys of the key join. An enrichment the filter, the readiness signal, the
 * group key or the partition echo reads is never deferred, because the page cannot be chosen without it.
 *
 * <p>The key join is the first candidate, by table name, that binds a {@code heavy} column, else the first by table
 * name: a body is what makes a read exceed its budget, so it is the one a candidate on other keys must not crowd out.
 * The table name breaks ties because the catalog fixes no enrichment order.
 *
 * @param keyJoin the join whose source grain key (and aligned source partition) the page selection projects; null when
 *     nothing is deferred
 * @param tables  the deferred enrichments' table names
 */
public record DeferredEnrichments(EnrichmentJoin keyJoin, Set<String> tables) {

    /** Nothing deferred: every enrichment is joined as the read always joined it. */
    public static final DeferredEnrichments NONE = new DeferredEnrichments(null, Set.of());

    public DeferredEnrichments {
        tables = Set.copyOf(tables);
    }

    /**
     * The enrichments of {@code model} reached only through {@code bound} columns: keyable, exposing at least one name
     * in {@code bound} and none in {@code readElsewhere}, on the key join's source keys.
     */
    public static DeferredEnrichments of(QueryEntityModel model, Collection<String> bound, Collection<String> readElsewhere) {
        final List<EnrichmentJoin> candidates = new ArrayList<>();
        for (final EnrichmentJoin enrichment : model.enrichments()) {
            if (enrichment.keyable()
                    && !Collections.disjoint(enrichment.exposedNames(), bound)
                    && Collections.disjoint(enrichment.exposedNames(), readElsewhere)) {
                candidates.add(enrichment);
            }
        }
        if (candidates.isEmpty()) {
            return NONE;
        }
        final EnrichmentJoin keyJoin = Collections.min(candidates, Comparator
                .comparing((EnrichmentJoin enrichment) -> !bindsHeavy(model, enrichment, bound))
                .thenComparing(enrichment -> enrichment.table().getName()));
        final Set<String> tables = new LinkedHashSet<>();
        for (final EnrichmentJoin candidate : candidates) {
            if (sameSourceKeys(keyJoin, candidate)) {
                tables.add(candidate.table().getName());
            }
        }
        return new DeferredEnrichments(keyJoin, tables);
    }

    /** Whether nothing is deferred. */
    public boolean isEmpty() {
        return tables.isEmpty();
    }

    /** Whether {@code bound} names a {@code heavy} column of {@code enrichment}. */
    private static boolean bindsHeavy(QueryEntityModel model, EnrichmentJoin enrichment, Collection<String> bound) {
        for (final String name : bound) {
            final QueryFieldBinding binding = model.bindings().get(name);
            if (binding != null && binding.heavy() && enrichment.exposedNames().contains(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameSourceKeys(EnrichmentJoin a, EnrichmentJoin b) {
        if (!a.sourceKey().getQualifiedName().equals(b.sourceKey().getQualifiedName())
                || a.partitionAligned() != b.partitionAligned()) {
            return false;
        }
        return !a.partitionAligned() || a.sourcePartition().getQualifiedName().equals(b.sourcePartition().getQualifiedName());
    }
}
