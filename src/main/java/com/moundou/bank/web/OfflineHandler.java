package com.moundou.bank.web;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.servlet.ModelAndView;

@ControllerAdvice
public class OfflineHandler {

    @ExceptionHandler({
            DataAccessException.class,
            TransactionException.class
    })
    public ModelAndView offline(HttpServletRequest request) {
        ModelAndView view = new ModelAndView("offline");
        view.setStatus(HttpStatus.SERVICE_UNAVAILABLE);
        view.addObject("nothingSaved", "POST".equals(request.getMethod()));
        return view;
    }
}