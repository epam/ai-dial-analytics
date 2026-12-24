package com.epam.aidial.analytics.configuration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PullPropertiesTest {

    @ParameterizedTest
    @ValueSource(strings = {"-1B", "0B", "2GB"})
    void bodyLimitThatCannotBeAppliedIsRefused(String size) {
        assertThatThrownBy(() -> new PullProperties(1, DataSize.parse(size)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("pull.max-request-bytes");
    }

    @Test
    void bodyLimitAtTheBoundsIsAccepted() {
        assertThat(new PullProperties(1, DataSize.ofBytes(1)).maxRequestBytes().toBytes()).isEqualTo(1);
        assertThat(new PullProperties(1, DataSize.ofGigabytes(1)).maxRequestBytes()).isEqualTo(DataSize.ofGigabytes(1));
    }
}
