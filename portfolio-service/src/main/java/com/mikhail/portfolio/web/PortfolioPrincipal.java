package com.mikhail.portfolio.web;

import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.security.SessionUser;
import com.mikhail.portfolio.service.PortfolioService.OwnerIdentity;

final class PortfolioPrincipal {
    private PortfolioPrincipal() {
    }

    static OwnerIdentity ownerIdentity(SessionUser user) {
        if (user == null || user.userId() <= 0) {
            throw new InvalidCredentialsException();
        }
        return new OwnerIdentity(user.userId(), user.getUsername());
    }
}
