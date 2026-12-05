package com.moundou.bank.web;

import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.servlet.ModelAndView;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fast suite. A database outage that fails a request outside any controller, in a filter
 * such as sign-in, still shows the offline page (MB-45; D3, AVL-2), not a generic error.
 * OfflineHandler covers failures inside controllers; this covers the rest, through Spring
 * Boot's error page (/error). Anything else keeps the ordinary error page.
 */
class OfflineErrorViewsTests {

    final OfflineErrorViews views = new OfflineErrorViews();

    private static MockHttpServletRequest failedWith(String method, Throwable error) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/error");
        request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, error);
        return request;
    }

    @Test
    void aDatabaseOutageInAFilterIsTheOfflinePage() {
        ModelAndView view = views.resolveErrorView(failedWith("GET",
                new CannotCreateTransactionException("Could not open JDBC Connection")), HttpStatus.INTERNAL_SERVER_ERROR, Map.of());

        assertThat(view.getViewName()).isEqualTo("offline");
        assertThat(view.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(view.getModel()).containsEntry("nothingSaved", false);
    }

    @Test
    void anOutageWrappedInsideAnotherErrorIsFoundToo() {                        // filters wrap what they throw
        ModelAndView view = views.resolveErrorView(failedWith("POST",
                new IllegalStateException("sign-in failed", new CannotGetJdbcConnectionException("refused"))),
                HttpStatus.INTERNAL_SERVER_ERROR, Map.of());

        assertThat(view.getViewName()).isEqualTo("offline");
        assertThat(view.getModel()).as("a form was sent").containsEntry("nothingSaved", true);
    }

    @Test
    void anyOtherErrorKeepsTheOrdinaryErrorPage() {
        assertThat(views.resolveErrorView(failedWith("GET", new IllegalStateException("a bug")),
                HttpStatus.INTERNAL_SERVER_ERROR, Map.of())).isNull();
        assertThat(views.resolveErrorView(new MockHttpServletRequest("GET", "/error"), HttpStatus.NOT_FOUND, Map.of()))
                .as("no exception at all, such as a 404").isNull();
    }
}
