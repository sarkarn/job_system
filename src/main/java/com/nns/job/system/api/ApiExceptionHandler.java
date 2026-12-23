package com.nns.job.system.api;

import com.nns.job.system.core.error.InvalidRunRequestException;
import com.nns.job.system.core.error.JobInactiveException;
import com.nns.job.system.core.error.JobNotFoundException;
import com.nns.job.system.core.error.RunNotFoundException;
import com.nns.job.system.core.error.RunNotResumableException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Turns the job system's exceptions into RFC 9457 problem responses. */
@RestControllerAdvice
class ApiExceptionHandler {

    @ExceptionHandler({JobNotFoundException.class, RunNotFoundException.class})
    ProblemDetail notFound(RuntimeException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
    }

    @ExceptionHandler({JobInactiveException.class, RunNotResumableException.class})
    ProblemDetail conflict(RuntimeException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
    }

    @ExceptionHandler(InvalidRunRequestException.class)
    ProblemDetail badRequest(InvalidRunRequestException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
    }

    /** An unreadable body; an unknown override arrives here wrapped by the JSON reader. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail unreadable(HttpMessageNotReadableException ex) {
        Throwable cause = ex;
        while (cause != null && !(cause instanceof InvalidRunRequestException)) {
            cause = cause.getCause();
        }
        String detail = cause != null ? cause.getMessage() : "The request body is not valid JSON for this endpoint";
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail);
    }
}
