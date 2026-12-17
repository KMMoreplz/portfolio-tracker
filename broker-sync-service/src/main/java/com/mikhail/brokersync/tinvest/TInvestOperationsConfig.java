package com.mikhail.brokersync.tinvest;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;

/** Explicit transport settings; no Spring wiring, credential discovery or environment fallback. */
public final class TInvestOperationsConfig {

    public enum Environment {
        PRODUCTION("https://invest-public-api.tbank.ru/rest/", "OperationsService/GetOperationsByCursor", "UsersService/GetAccounts"),
        SANDBOX("https://sandbox-invest-public-api.tbank.ru/rest/", "SandboxService/GetSandboxOperationsByCursor", "SandboxService/GetSandboxAccounts");

        private final URI base;
        private final String rpc;
        private final String accountsRpc;

        Environment(String base, String rpc, String accountsRpc) {
            this.base = URI.create(base);
            this.rpc = rpc;
            this.accountsRpc = accountsRpc;
        }
    }

    private static final String RPC_PREFIX = "tinkoff.public.invest.api.contract.v1.";
    private final URI operationsEndpoint;
    private final URI accountsEndpoint;
    private final URI portfolioEndpoint;
    private final URI positionsEndpoint;
    private final URI instrumentEndpoint;
    private final URI currencyEndpoint;
    private final Environment environment;
    private final boolean loopback;
    private final Duration requestTimeout;
    private final Duration readBudget;

    private TInvestOperationsConfig(Environment environment, URI base, Duration requestTimeout, Duration readBudget, boolean loopback) {
        this.operationsEndpoint = base.resolve(RPC_PREFIX + Objects.requireNonNull(environment).rpc);
        this.accountsEndpoint = base.resolve(RPC_PREFIX + environment.accountsRpc);
        this.portfolioEndpoint = base.resolve(RPC_PREFIX + (environment == Environment.PRODUCTION
                ? "OperationsService/GetPortfolio" : "SandboxService/GetSandboxPortfolio"));
        this.positionsEndpoint = base.resolve(RPC_PREFIX + (environment == Environment.PRODUCTION
                ? "OperationsService/GetPositions" : "SandboxService/GetSandboxPositions"));
        this.instrumentEndpoint = base.resolve(RPC_PREFIX + "InstrumentsService/GetInstrumentBy");
        this.currencyEndpoint = base.resolve(RPC_PREFIX + "InstrumentsService/CurrencyBy");
        this.environment = environment;
        this.loopback = loopback;
        this.requestTimeout = positive(requestTimeout);
        this.readBudget = positive(readBudget);
    }

    public static TInvestOperationsConfig forEnvironment(Environment environment, Duration requestTimeout, Duration readBudget) {
        return new TInvestOperationsConfig(environment, Objects.requireNonNull(environment).base, requestTimeout, readBudget, false);
    }

    public static TInvestOperationsConfig loopback(Environment environment, URI base, Duration requestTimeout, Duration readBudget) {
        if (base == null || !"http".equals(base.getScheme()) || !"127.0.0.1".equals(base.getHost())
                || base.getPort() < 1 || base.getPort() > 65535 || !"/rest/".equals(base.getRawPath())
                || base.getRawUserInfo() != null || base.getRawQuery() != null || base.getRawFragment() != null) {
            throw new IllegalArgumentException("Expected an explicit IPv4 loopback REST base");
        }
        return new TInvestOperationsConfig(environment, base, requestTimeout, readBudget, true);
    }

    URI operationsEndpoint() { return operationsEndpoint; }
    URI accountsEndpoint() { return accountsEndpoint; }
    URI portfolioEndpoint() { return portfolioEndpoint; }
    URI positionsEndpoint() { return positionsEndpoint; }
    URI instrumentEndpoint() { return instrumentEndpoint; }
    URI currencyEndpoint() { return currencyEndpoint; }
    Environment environment() { return environment; }
    boolean loopback() { return loopback; }
    Duration requestTimeout() { return requestTimeout; }
    Duration readBudget() { return readBudget; }

    private static Duration positive(Duration duration) {
        try {
            if (duration != null && duration.toNanos() > 0) return duration;
        } catch (ArithmeticException tooLarge) {
            // Do not retain a caller-controlled value in diagnostics.
        }
        throw new IllegalArgumentException("Expected a positive timeout representable in nanoseconds");
    }
}
