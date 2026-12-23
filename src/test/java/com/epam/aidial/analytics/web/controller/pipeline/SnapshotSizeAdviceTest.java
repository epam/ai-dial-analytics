package com.epam.aidial.analytics.web.controller.pipeline;

import com.epam.aidial.analytics.configuration.PullProperties;
import com.epam.aidial.analytics.exception.PayloadTooLargeException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.util.unit.DataSize;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The byte limit of a snapshot body, with and without a declared length. */
class SnapshotSizeAdviceTest {

    private final SnapshotSizeAdvice advice = new SnapshotSizeAdvice(() -> new PullProperties(10, DataSize.ofBytes(8)));

    @Test
    void bodyAtTheLimitIsPassedOnWhole() throws IOException {
        final HttpInputMessage read = advice.beforeBodyRead(message(stream("12345678"), -1), null, null, null);

        assertThat(read.getBody()).hasContent("12345678");
    }

    @Test
    void chunkedBodyIsReadNoFurtherThanTheLimit() {
        final InputStream body = stream("123456789-and-more");

        assertThatThrownBy(() -> advice.beforeBodyRead(message(body, -1), null, null, null))
                .isInstanceOf(PayloadTooLargeException.class).hasMessageContaining("pull.max-request-bytes (8 bytes)");
        assertThat(body).hasContent("-and-more");
    }

    @Test
    void declaredLengthOverTheLimitIsRefusedUnread() {
        final InputStream body = stream("123456789");

        assertThatThrownBy(() -> advice.beforeBodyRead(message(body, 9), null, null, null))
                .isInstanceOf(PayloadTooLargeException.class);
        assertThat(body).hasContent("123456789");
    }

    private static InputStream stream(String body) {
        return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
    }

    private static HttpInputMessage message(InputStream body, long length) {
        final HttpHeaders headers = new HttpHeaders();
        if (length >= 0) {
            headers.setContentLength(length);
        }
        return new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return body;
            }

            @Override
            public HttpHeaders getHeaders() {
                return headers;
            }
        };
    }
}
