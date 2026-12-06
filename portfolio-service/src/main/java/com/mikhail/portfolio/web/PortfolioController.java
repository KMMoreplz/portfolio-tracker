package com.mikhail.portfolio.web;

import com.mikhail.portfolio.model.Portfolio;
import com.mikhail.portfolio.notification.NotificationEvent;
import com.mikhail.portfolio.notification.PortfolioEventPublisher;
import com.mikhail.portfolio.service.PortfolioService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.mikhail.portfolio.security.SessionUser;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.List;

import static com.mikhail.portfolio.web.PortfolioPrincipal.ownerIdentity;

@RestController
@RequestMapping("/api/portfolios")
public class PortfolioController {

    private final PortfolioService portfolioService;
    private final PortfolioEventPublisher eventPublisher;

    public PortfolioController(PortfolioService portfolioService,
                               PortfolioEventPublisher eventPublisher) {
        this.portfolioService = portfolioService;
        this.eventPublisher = eventPublisher;
    }

    @PostMapping
    public ResponseEntity<PortfolioDto> create(@AuthenticationPrincipal SessionUser user,
                                               @Valid @RequestBody CreatePortfolioRequestDto dto,
                                               UriComponentsBuilder uriBuilder) {
        Portfolio created = portfolioService.create(ownerIdentity(user), dto);
        eventPublisher.publish(NotificationEvent.portfolioCreated(created, ownerIdentity(user).userId()));
        URI location = uriBuilder.path("/api/portfolios/{id}").buildAndExpand(created.getId()).toUri();
        return ResponseEntity.created(location).body(PortfolioDto.from(created));
    }

    @GetMapping
    public List<PortfolioDto> list(@AuthenticationPrincipal SessionUser user) {
        return portfolioService.list(ownerIdentity(user)).stream().map(PortfolioDto::from).toList();
    }

    @GetMapping("/{id}")
    public PortfolioDto get(@AuthenticationPrincipal SessionUser user, @PathVariable Long id) {
        return PortfolioDto.from(portfolioService.getById(ownerIdentity(user), id));
    }

    @PutMapping("/{id}")
    public PortfolioDto update(@AuthenticationPrincipal SessionUser user, @PathVariable Long id,
                               @Valid @RequestBody UpdatePortfolioRequestDto dto) {
        return PortfolioDto.from(portfolioService.update(ownerIdentity(user), id, dto));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal SessionUser user, @PathVariable Long id) {
        Portfolio deleted = portfolioService.delete(ownerIdentity(user), id);
        eventPublisher.publish(NotificationEvent.portfolioDeleted(deleted, ownerIdentity(user).userId()));
    }
}
