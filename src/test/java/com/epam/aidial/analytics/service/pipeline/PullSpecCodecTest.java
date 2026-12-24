package com.epam.aidial.analytics.service.pipeline;

import com.epam.aidial.analytics.configuration.JsonMapperConfiguration;
import com.epam.aidial.analytics.service.pipeline.model.PullSpec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A stored {@code pull} declaration reads back as authored, its defaults filled in on request only. */
class PullSpecCodecTest {

    private final PipelineSpecCodec codec = new PipelineSpecCodec(new JsonMapperConfiguration().jsonMapper());

    @Test
    void fullDeclarationRoundTrips() {
        final PullSpec spec = new PullSpec(new PullSpec.Source("dial-core", "v1/budgets", "budgets", Map.of("formatVersion", 1),
                new PullSpec.AsOf("builtAt", "3m"), "2m"), List.of(new PullSpec.Column("limit_month", "limits.month")),
                new PullSpec.Write("history", List.of("id", "origin"), "updatedAt"), new PullSpec.Guards(5, true));

        final String json = codec.write(spec);

        assertThat(codec.read(PipelineKind.PULL, json)).isEqualTo(spec);
        assertThat(json).contains("\"as_of\"", "\"max_age\"", "\"confirm_after\"", "\"changed_at\"", "\"max_closed_percent\"");
    }

    @Test
    void omittedMembersStayAbsentUntilDefaultsAreAsked() {
        final PullSpec spec = new PullSpec(new PullSpec.Source("dial-core", "v1/budgets", "budgets", null, null, null), null, null, null);

        final String json = codec.write(spec);

        assertThat(json).doesNotContain("guards", "confirm_after", "as_of", "null");
        final PullSpec read = (PullSpec) codec.read(PipelineKind.PULL, json);
        assertThat(read).isEqualTo(spec);
        assertThat(read.withDefaults().source().confirmAfter()).isEqualTo("90s");
        assertThat(read.withDefaults().guards()).isEqualTo(new PullSpec.Guards(20, false));
    }
}
