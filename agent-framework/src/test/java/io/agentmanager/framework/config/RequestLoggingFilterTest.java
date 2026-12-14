package io.agentmanager.framework.config;

import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestLoggingFilterTest {

    private RequestLoggingFilter filter;
    private Logger filterLogger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        filter = new RequestLoggingFilter();
        filterLogger = (Logger) LoggerFactory.getLogger(RequestLoggingFilter.class);
        appender = new ListAppender<>();
        appender.start();
        filterLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        filterLogger.detachAppender(appender);
        MDC.clear();
    }

    @Test
    void aguiRunsShouldBeRecognizedAsSseWithoutRequestResponseLogs() throws Exception {
        var req = new MockHttpServletRequest("POST", "/agui/runs");
        req.addHeader("X-User-Id", "u-1");
        var resp = new MockHttpServletResponse();
        var capturedSessionId = new AtomicReference<String>("unset");

        assertTrue(RequestLoggingFilter.isSseEndpoint(req));
        assertNull(RequestLoggingFilter.extractSessionId(req));

        filter.doFilter(req, resp, (r, s) -> capturedSessionId.set(MDC.get(RequestLoggingFilter.MDC_SESSION_ID)));

        assertNull(capturedSessionId.get());
        assertTrue(appender.list.isEmpty());
        assertNull(MDC.get(RequestLoggingFilter.MDC_REQUEST_ID));
    }

    @Test
    void aguiThreadEventsShouldBeRecognizedAsSseAndPopulateSessionIdMdc() throws Exception {
        var req = new MockHttpServletRequest("GET", "/agui/threads/sid-42/events");
        req.addHeader("X-User-Id", "u-2");
        var resp = new MockHttpServletResponse();
        var capturedSessionId = new AtomicReference<String>();
        var capturedUserId = new AtomicReference<String>();

        assertTrue(RequestLoggingFilter.isSseEndpoint(req));
        assertEquals("sid-42", RequestLoggingFilter.extractSessionId(req));

        filter.doFilter(req, resp, (r, s) -> {
            capturedSessionId.set(MDC.get(RequestLoggingFilter.MDC_SESSION_ID));
            capturedUserId.set(MDC.get(RequestLoggingFilter.MDC_USER_ID));
        });

        assertEquals("sid-42", capturedSessionId.get());
        assertEquals("u-2", capturedUserId.get());
        assertTrue(appender.list.isEmpty());
        assertNull(MDC.get(RequestLoggingFilter.MDC_SESSION_ID));
    }

    @Test
    void nonSseEndpointShouldEmitRequestAndResponseLogs() throws Exception {
        var req = new MockHttpServletRequest("GET", "/health");
        var resp = new MockHttpServletResponse();

        assertFalse(RequestLoggingFilter.isSseEndpoint(req));

        filter.doFilter(req, resp, (r, s) -> {});

        assertEquals(2, appender.list.size());
        assertTrue(appender.list.get(0).getFormattedMessage().startsWith(">>> GET /health"));
        assertTrue(appender.list.get(1).getFormattedMessage().startsWith("<<< GET /health"));
    }
}
