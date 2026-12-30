package io.github.sarkarn.kheya.api;

import io.github.sarkarn.kheya.core.error.InvalidRunRequestException;
import io.github.sarkarn.kheya.core.error.GroupBusyException;
import io.github.sarkarn.kheya.core.error.JobAlreadyRunningException;
import io.github.sarkarn.kheya.core.error.RunNotCancellableException;
import io.github.sarkarn.kheya.core.error.RunRejectedException;
import io.github.sarkarn.kheya.core.error.RunNotReplayableException;
import io.github.sarkarn.kheya.definition.DefinitionException;
import io.github.sarkarn.kheya.core.error.JobInactiveException;
import io.github.sarkarn.kheya.core.error.JobNotFoundException;
import io.github.sarkarn.kheya.core.error.RunNotFoundException;
import io.github.sarkarn.kheya.core.error.RunNotResumableException;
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

    @ExceptionHandler({GroupBusyException.class, JobInactiveException.class, RunNotResumableException.class, RunNotCancellableException.class,
            RunNotReplayableException.class})
    ProblemDetail conflict(RuntimeException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
    }

    /** 409, with the run in progress, so a client can follow it instead. */
    @ExceptionHandler(JobAlreadyRunningException.class)
    ProblemDetail alreadyRunning(JobAlreadyRunningException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
        if (ex.getRunningRunId() != null) {
            problem.setProperty("runningRunId", ex.getRunningRunId());
            problem.setProperty("runningRun", "/api/v1/runs/" + ex.getRunningRunId());
        }
        return problem;
    }

    /** Definitions that cannot be used: 422, with each problem. */
    @ExceptionHandler(DefinitionException.class)
    ProblemDetail invalidDefinitions(DefinitionException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT,
                "The job definitions are not valid; nothing was changed");
        problem.setProperty("problems", ex.problems());
        return problem;
    }

    @ExceptionHandler(RunRejectedException.class)
    ProblemDetail rejected(RunRejectedException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
    }

    @ExceptionHandler(io.github.sarkarn.kheya.core.error.IdempotencyKeyReusedException.class)
    ProblemDetail keyReused(RuntimeException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, ex.getMessage());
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
