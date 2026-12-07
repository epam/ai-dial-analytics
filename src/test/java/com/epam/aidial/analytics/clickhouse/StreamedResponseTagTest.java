package com.epam.aidial.analytics.clickhouse;

import com.clickhouse.client.api.Client;
import com.clickhouse.client.api.query.QueryResponse;
import com.clickhouse.client.api.query.QuerySettings;
import com.clickhouse.data.ClickHouseFormat;
import com.epam.aidial.analytics.clickhouse.replication.ReplicaMeters;
import com.epam.aidial.analytics.configuration.ClickHouseProperties;
import com.epam.aidial.analytics.exception.ClickHouseUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/** A streamed response that names no exception tag is refused, because its error block could not be told from rows. */
class StreamedResponseTagTest {

    /** The refusal reaches the caller as an outage with its own message, not as a rejected statement. */
    @Test
    void streamRefusesResponseWithoutExceptionTag() {
        final QueryResponse response = mock(QueryResponse.class);
        given(response.getFormat()).willReturn(ClickHouseFormat.RowBinaryWithNamesAndTypes);
        final Client client = mock(Client.class);
        given(client.query(anyString(), any(QuerySettings.class))).willReturn(CompletableFuture.completedFuture(response));
        final ClickHouseClientWrapper wrapper = new ClickHouseClientWrapper(
                new ClickHouseProperties("localhost", 8123, null, "default", ""), TestClickHouseSpans.noop(),
                new ReplicaMeters(new SimpleMeterRegistry()), ClickHouseClients.readConnections(false, 0, false, 0));
        ReflectionTestUtils.setField(wrapper, "client", client);

        assertThatThrownBy(() -> wrapper.stream("SELECT 1", new QuerySettings().setQueryId("adas-query-stream-1"), row -> { }))
                .isInstanceOf(ClickHouseUnavailableException.class)
                .hasMessageContaining(StreamedResponses.EXCEPTION_TAG_HEADER)
                .hasMessageContaining("26.3");
    }
}
