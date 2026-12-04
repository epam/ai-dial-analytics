package com.epam.aidial.analytics.web.controller.query;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Ends a streamed CSV export that failed after its first byte ({@link CsvStreamer#END_INCOMPLETE}) without completing
 * its response, so the client's read of the body fails instead of ending cleanly.
 *
 * <p>Tomcat closes a committed response without its final chunk, and includes no error page in it, only for an exception
 * whose root cause is its {@link ClientAbortException}; for any other it includes the error page after the records. That
 * exception cannot leave the controller: Spring MVC answers it as a disconnected client and the response completes
 * cleanly, which the real-socket test showed. So it is thrown here, from a filter outside Spring MVC; no filter around it
 * catches an exception.
 *
 * <p>A marked export returns normally. Should anything after it still throw, the exception is replaced by the same
 * abort, because left to the container it would be answered with an error page after the records. Only its type is
 * logged: a failure message can quote the client's statement.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnProperty(prefix = "query.csv", name = "streaming", havingValue = "true")
class CsvIncompleteResponseFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } catch (ServletException | IOException | RuntimeException | Error e) {
            if (request.getAttribute(CsvStreamer.END_INCOMPLETE) == null) {
                throw e;
            }
            logger.error("A streamed CSV export left an exception after its first byte: " + e.getClass().getName());
        }
        if (request.getAttribute(CsvStreamer.END_INCOMPLETE) != null) {
            throw new ClientAbortException("the CSV export failed after its first byte; its response is left incomplete");
        }
    }
}
