package com.epam.aidial.analytics.service.enrichment.support;

import com.epam.aidial.analytics.service.query.DialUsageLogTestModel;
import com.epam.aidial.analytics.service.query.EnrichmentJoin;
import com.epam.aidial.analytics.service.query.QueryEntityModel;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class DeferredEnrichmentsTest {

    private static final String BODY = DialUsageLogTestModel.payload("request_body");
    private static final String SESSION = DialUsageLogTestModel.ENRICHMENT_COLUMN;
    private static final QueryEntityModel MODEL = DialUsageLogTestModel.modelWithAlignedPayloadAndKeyedEnrichment();

    @Test
    void boundBodyUnderFilterOnAnotherEnrichmentIsDeferred() {
        final DeferredEnrichments deferred = DeferredEnrichments.of(MODEL, Set.of(BODY), Set.of("request_time", SESSION));

        assertThat(deferred.tables()).containsExactly(DialUsageLogTestModel.PAYLOAD);
        assertThat(deferred.keyJoin().table().getName()).isEqualTo(DialUsageLogTestModel.PAYLOAD);
    }

    @Test
    void enrichmentReadOutsideTheBindingsIsNotDeferred() {
        assertThat(DeferredEnrichments.of(MODEL, Set.of(BODY), Set.of(DialUsageLogTestModel.payload("request_tags"))).isEmpty())
                .isTrue();
        assertThat(DeferredEnrichments.of(MODEL, Set.of(SESSION), Set.of(SESSION)).isEmpty()).isTrue();
    }

    @Test
    void unkeyedJoinIsNotDeferred() {
        assertThat(DeferredEnrichments.of(DialUsageLogTestModel.model(), Set.of(BODY), Set.of()).isEmpty()).isTrue();
    }

    @Test
    void enrichmentsOnOtherSourceKeysThanTheKeyJoinAreNotDeferred() {
        final DeferredEnrichments deferred = DeferredEnrichments.of(MODEL, Set.of(BODY, SESSION), Set.of());

        // The payload is aligned on request_time and the identity join is not, so only the first by name is deferred.
        assertThat(deferred.tables()).containsExactly(DialUsageLogTestModel.PAYLOAD);
    }

    /**
     * A light bound enrichment on other keys whose name sorts first does not crowd out a bound body: the key join is the
     * candidate binding a heavy column, so the body is the one read for the page's keys.
     */
    @Test
    void keyJoinPrefersTheCandidateBindingHeavyColumns() {
        final EnrichmentJoin identity = MODEL.enrichments().get(1);
        final EnrichmentJoin early = EnrichmentJoin.keyed(DSL.table(DSL.name("aaa_identity")), identity.sourceKey(),
                DSL.field(DSL.name("aaa_identity", "event_id")), null, null, identity.exposedNames(), null);
        final QueryEntityModel model = new QueryEntityModel(MODEL.entity(), MODEL.table(), MODEL.bindings(),
                List.of(MODEL.enrichments().getFirst(), early), MODEL.baseSchema(), null, MODEL.partitionLocal());

        final DeferredEnrichments deferred = DeferredEnrichments.of(model, Set.of(BODY, SESSION), Set.of());

        assertThat(deferred.keyJoin().table().getName()).isEqualTo(DialUsageLogTestModel.PAYLOAD);
        assertThat(deferred.tables()).containsExactly(DialUsageLogTestModel.PAYLOAD);
        assertThat(DeferredEnrichments.of(model, Set.of(SESSION), Set.of()).tables()).containsExactly("aaa_identity");
    }
}
