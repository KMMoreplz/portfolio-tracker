package com.mikhail.brokersync.credentials;

import com.mikhail.brokersync.ImportAcquisition;
import com.mikhail.common.broker.BrokerAcquisition;
import com.mikhail.brokersync.tinvest.TInvestOperationsClient;
import com.mikhail.brokersync.tinvest.TInvestOperationsConfig;
import com.mikhail.common.broker.BrokerPeer;
import com.mikhail.common.broker.BrokerScope;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Function;

public final class BrokerWorkload {
    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.shared();
    private final BrokerPeer portfolio;
    private final ImportAcquisition imports;
    private final BrokerCredentialVault vault;
    private final Function<TInvestOperationsConfig.Environment, TInvestOperationsClient> clients;

    public BrokerWorkload(BrokerPeer portfolio, BrokerCredentialVault vault,
                          Function<TInvestOperationsConfig.Environment, TInvestOperationsClient> clients) {
        this(portfolio,vault,clients,null);
    }

    public BrokerWorkload(BrokerPeer portfolio, BrokerCredentialVault vault,
                          Function<TInvestOperationsConfig.Environment, TInvestOperationsClient> clients, ImportAcquisition imports) {
        this.portfolio = portfolio; this.vault = vault; this.clients = clients; this.imports=imports;
    }

    public BrokerCredentialVault.Scope reserve(String permit, String proof) {
        var answer = portfolio.call("reserve", permit, proof);
        return answer.length == 6 ? scope(BrokerScope.parse(answer, 0)) : null;
    }

    public String[] incoming(String[] request) {
        if (request.length==2 && request[0].equals("import-page")) {
            if (imports==null) return new String[]{BrokerAcquisition.Step.DENIED.name()};
            var command=BrokerAcquisition.decode(request[1]);
            try (var client=clients.apply(TInvestOperationsConfig.Environment.valueOf(command.scope().environment()))) {
                return new String[]{imports.advance(command,vault,client).name()};
            }
        }
        if (request.length==2 && request[0].equals("import-progress")) {
            return imports==null ? outcome(false) : imports.progress(BrokerAcquisition.decode(request[1]),vault);
        }
        if (request.length==5 && request[0].equals("import-evidence")) {
            if (imports==null) return outcome(false);
            return imports.evidence(BrokerAcquisition.decode(request[1]),Integer.parseInt(request[2]),
                    UUID.fromString(request[3]),Integer.parseInt(request[4]),vault);
        }
        if (request.length < 7) return outcome(false);
        var scope = scope(BrokerScope.parse(request, 1));
        if (request.length == 7 && request[0].equals("stored")) return outcome(vault.stored(scope));
        if (request.length == 7 && request[0].equals("rotate")) return outcome(vault.rotateCurrent(scope) != BrokerCredentialVault.RotationResult.STALE);
        if (!((request.length == 7 && request[0].equals("discover")) || (request.length == 8 && request[0].equals("probe"))
                || (request.length == 8 && request[0].equals("portfolio"))
                || (request.length == 9 && request[0].equals("read-check")))) return outcome(false);
        try (var client = clients.apply(TInvestOperationsConfig.Environment.valueOf(scope.environment().name()))) {
            return switch (request[0]) {
                case "discover" -> vault.discoverAccounts(scope, scope.depositId(), client).toArray(String[]::new);
                case "probe" -> { vault.probeOperations(scope, null, request[7], client); yield outcome(true); }
                case "portfolio" -> BrokerPeer.portfolioFields(JSON.writeValueAsString(vault.readPortfolio(scope, request[7], client)));
                case "read-check" -> { vault.probeOperations(scope, UUID.fromString(request[7]), request[8], client); yield outcome(true); }
                default -> throw new IllegalStateException("Unexpected workload operation");
            };
        }
    }

    public static BrokerCredentialVault.Authority authority(BrokerPeer portfolio) {
        return (action, s, ref, external) -> Arrays.equals(outcome(true), portfolio.call("permits",
                new BrokerScope(s.depositId(), s.connectionId(), s.ownerId(), s.accountId(), s.environment().name(), s.generation())
                        .fields(action.name(), ref == null ? "" : ref.toString(), external == null ? "" : external)));
    }

    private static BrokerCredentialVault.Scope scope(BrokerScope s) {
        return new BrokerCredentialVault.Scope(s.depositId(), s.connectionId(), s.ownerId(), s.accountId(),
                BrokerCredentialVault.Environment.valueOf(s.environment()), s.generation());
    }
    private static String[] outcome(boolean success) { return new String[]{success ? "ALLOW" : "DENY"}; }
}
