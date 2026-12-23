package com.epam.aidial.analytics.web.controller.pipeline;

import com.epam.aidial.analytics.configuration.PullProperties;
import com.epam.aidial.analytics.exception.PayloadTooLargeException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectFactory;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;

/**
 * Refuses a snapshot body over {@code pull.max-request-bytes} before it is parsed. A body without a {@code Content-Length}
 * is read up to the limit and no further. It runs after the runner-contract check, whose refusal therefore wins.
 */
@ControllerAdvice(assignableTypes = PullSnapshotController.class)
@RequiredArgsConstructor
public class SnapshotSizeAdvice extends RequestBodyAdviceAdapter {

    /** Resolved on use: a web test slice loads every advice and no configuration properties. */
    private final ObjectFactory<PullProperties> properties;

    @Override
    public boolean supports(MethodParameter parameter, Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage message, MethodParameter parameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        final long limit = properties.getObject().maxRequestBytes().toBytes();
        if (message.getHeaders().getContentLength() > limit) {
            throw tooLarge(limit);
        }
        final byte[] body = message.getBody().readNBytes((int) Math.min(limit + 1, Integer.MAX_VALUE - 8));
        if (body.length > limit) {
            throw tooLarge(limit);
        }
        return new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return new ByteArrayInputStream(body);
            }

            @Override
            public HttpHeaders getHeaders() {
                return message.getHeaders();
            }
        };
    }

    private static PayloadTooLargeException tooLarge(long limit) {
        return new PayloadTooLargeException("the request body is larger than pull.max-request-bytes (" + limit + " bytes)");
    }
}
