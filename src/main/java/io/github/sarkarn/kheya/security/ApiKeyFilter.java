package io.github.sarkarn.kheya.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * Authenticates a request whose X-API-Key header holds one of the configured keys, as the key's
 * name with its role. Keys are compared as SHA-256 digests in constant time, so timing reveals
 * neither content nor length. A request without a valid key goes on unauthenticated and is
 * refused with 401 where a key is needed.
 */
class ApiKeyFilter extends OncePerRequestFilter {

    static final String HEADER = "X-API-Key";

    /** A configured key: its name, its role and the digest of the key itself. */
    record Key(String name, ApiRole role, byte[] digest) {

        static Key of(String name, ApiRole role, String key) {
            return new Key(name, role, ApiKeyFilter.digest(key));
        }
    }

    private final List<Key> keys;

    ApiKeyFilter(List<Key> keys) {
        this.keys = List.copyOf(keys);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String presented = request.getHeader(HEADER);
        Key key = presented == null ? null : match(presented);
        if (key != null) {
            var authentication = new PreAuthenticatedAuthenticationToken(key.name(), null, key.role().authorities());
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(authentication);
            SecurityContextHolder.setContext(context);
        }
        chain.doFilter(request, response);
    }

    private Key match(String presented) {
        byte[] digest = digest(presented);
        Key found = null;
        for (Key key : keys) {
            if (MessageDigest.isEqual(key.digest(), digest) && found == null) { // no early exit
                found = key;
            }
        }
        return found;
    }

    static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
