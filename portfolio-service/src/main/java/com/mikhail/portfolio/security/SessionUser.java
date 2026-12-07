package com.mikhail.portfolio.security;

import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.User;

/** Stable database identity captured when Spring Security authenticates the account. */
public final class SessionUser extends User {
    private final long userId;

    public SessionUser(long userId, String email, String passwordHash) {
        super(email, passwordHash, AuthorityUtils.createAuthorityList("ROLE_USER"));
        this.userId = userId;
    }

    public long userId() {
        return userId;
    }
}
