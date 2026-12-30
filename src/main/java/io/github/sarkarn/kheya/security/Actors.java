package io.github.sarkarn.kheya.security;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;

import java.util.Optional;

/** Who is making the current request: an API key's name, or {@code anonymous} where the API is open. */
public final class Actors {

    /** The actor of requests to an open API (local environment without keys). */
    public static final String ANONYMOUS = "anonymous";

    private Actors() {
    }

    /** The actor of the request this thread is serving; empty off a request thread (schedules, runs). */
    public static Optional<String> current() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof PreAuthenticatedAuthenticationToken key) {
            return Optional.of(key.getName());
        }
        if (authentication instanceof AnonymousAuthenticationToken) {
            return Optional.of(ANONYMOUS);
        }
        return Optional.empty();
    }
}
