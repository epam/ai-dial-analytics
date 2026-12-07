package com.epam.aidial.analytics.web.controller.query;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.apache.catalina.connector.ClientAbortException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** When the filter aborts a response: only for a marked export, whether its chain returned or threw. */
class CsvIncompleteResponseFilterTest {

    private final CsvIncompleteResponseFilter filter = new CsvIncompleteResponseFilter();
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void unmarkedRequestPassesThrough() {
        assertThatCode(() -> filter.doFilter(request, response, (req, res) -> { })).doesNotThrowAnyException();
    }

    @Test
    void markedRequestIsAbortedAfterItsChainReturns() {
        final FilterChain marking = (req, res) -> req.setAttribute(CsvStreamer.END_INCOMPLETE, Boolean.TRUE);

        assertThatThrownBy(() -> filter.doFilter(request, response, marking)).isInstanceOf(ClientAbortException.class);
    }

    @Test
    void markedRequestIsAbortedWhenItsChainThrows() {
        final FilterChain failing = (req, res) -> {
            req.setAttribute(CsvStreamer.END_INCOMPLETE, Boolean.TRUE);
            throw new ServletException("Handler dispatch failed", new OutOfMemoryError("test"));
        };

        assertThatThrownBy(() -> filter.doFilter(request, response, failing)).isInstanceOf(ClientAbortException.class);
    }

    @Test
    void unmarkedFailureIsLeftAsItIs() {
        final ServletException failure = new ServletException("boom");

        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            throw failure;
        })).isSameAs(failure);
    }
}
