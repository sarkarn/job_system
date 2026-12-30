package io.github.sarkarn.kheya.security;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;

import java.util.List;

/** What an API key may do. Each role includes the ones before it. */
public enum ApiRole {
    /** GET requests only. */
    READ,
    /** Also start, cancel, resume and replay runs, and pause and resume schedules. */
    OPERATE,
    /** Also reload definitions and read the audit log. */
    ADMIN;

    /** The Spring Security authorities of this role: ROLE_READ, ROLE_OPERATE, ... up to this one. */
    List<GrantedAuthority> authorities() {
        return AuthorityUtils.createAuthorityList(java.util.Arrays.stream(values())
                .filter(role -> role.ordinal() <= ordinal())
                .map(role -> "ROLE_" + role.name())
                .toArray(String[]::new));
    }
}
