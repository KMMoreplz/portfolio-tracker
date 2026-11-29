package com.mikhail.portfolio.web;

import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.service.PortfolioService.OwnerIdentity;
import org.springframework.security.oauth2.jwt.Jwt;

final class PortfolioPrincipal {

    private PortfolioPrincipal() {
    }

    static OwnerIdentity ownerIdentity(Jwt jwt) {
        long userId = switch (jwt.getClaims().get("userId")) {
            case Long id -> id;
            case Integer id -> id.longValue();
            case null, default -> throw new InvalidCredentialsException();
        };
        return new OwnerIdentity(userId, jwt.getSubject());
    }
}
