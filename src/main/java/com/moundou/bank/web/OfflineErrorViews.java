package com.moundou.bank.web;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorViewResolver;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.web.servlet.ModelAndView;

import java.util.Map;

/**
 * The offline page for a database outage that fails a request outside any controller, in
 * a filter such as sign-in (MB-45; D3, AVL-2). OutageTolerantSessionRepository stops the
 * session filter from failing; this covers whatever still does. OfflineHandler covers
 * failures inside controllers.
 *
 * Spring Boot sends a failed request to /error, and asks each ErrorViewResolver for a page;
 * this one answers first, and only for an outage anywhere in the error's chain of causes.
 * Anything else gets the ordinary error page. Specified by OfflineErrorViewsTests.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class OfflineErrorViews implements ErrorViewResolver {

    @Override
    public ModelAndView resolveErrorView(HttpServletRequest request, HttpStatus status, Map<String, Object> model) {
        if (!isOutage(request.getAttribute(RequestDispatcher.ERROR_EXCEPTION))) {
            return null;
        }
        return new ModelAndView("offline", Map.of("nothingSaved", "POST".equals(request.getMethod())),
                HttpStatus.SERVICE_UNAVAILABLE);
    }

    private static boolean isOutage(Object error) {
        Throwable cause = error instanceof Throwable throwable ? throwable : null;
        while (cause != null) {
            if (cause instanceof DataAccessException || cause instanceof TransactionException) {
                return true;
            }
            cause = cause.getCause() == cause ? null : cause.getCause();
        }
        return false;
    }
}
