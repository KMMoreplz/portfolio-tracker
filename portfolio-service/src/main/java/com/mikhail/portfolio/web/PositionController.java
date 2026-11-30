package com.mikhail.portfolio.web;

import com.mikhail.portfolio.model.Position;
import com.mikhail.portfolio.notification.NotificationEvent;
import com.mikhail.portfolio.notification.PortfolioEventPublisher;
import com.mikhail.portfolio.service.PositionService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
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
@RequestMapping("/api/portfolios/{portfolioId}/positions")
public class PositionController {

    private final PositionService positionService;
    private final PortfolioEventPublisher eventPublisher;

    public PositionController(PositionService positionService,
                              PortfolioEventPublisher eventPublisher) {
        this.positionService = positionService;
        this.eventPublisher = eventPublisher;
    }

    @GetMapping
    public List<PositionDto> list(@AuthenticationPrincipal Jwt jwt, @PathVariable Long portfolioId) {
        return positionService.listByPortfolio(ownerIdentity(jwt), portfolioId).stream().map(PositionDto::from).toList();
    }

    @PostMapping
    public ResponseEntity<PositionDto> add(@AuthenticationPrincipal Jwt jwt, @PathVariable Long portfolioId,
                                           @Valid @RequestBody CreatePositionRequestDto dto,
                                           UriComponentsBuilder uriBuilder) {
        Position created = positionService.add(ownerIdentity(jwt), portfolioId, dto);
        eventPublisher.publish(NotificationEvent.positionCreated(created, ownerIdentity(jwt).userId()));
        URI location = uriBuilder
                .path("/api/portfolios/{portfolioId}/positions/{positionId}")
                .buildAndExpand(portfolioId, created.getId())
                .toUri();
        return ResponseEntity.created(location).body(PositionDto.from(created));
    }

    @GetMapping("/{positionId}")
    public PositionDto get(@AuthenticationPrincipal Jwt jwt, @PathVariable Long portfolioId, @PathVariable Long positionId) {
        return PositionDto.from(positionService.get(ownerIdentity(jwt), portfolioId, positionId));
    }

    @PutMapping("/{positionId}")
    public PositionDto update(@AuthenticationPrincipal Jwt jwt, @PathVariable Long portfolioId, @PathVariable Long positionId,
                              @Valid @RequestBody UpdatePositionRequestDto dto) {
        Position updated = positionService.update(ownerIdentity(jwt), portfolioId, positionId, dto);
        eventPublisher.publish(NotificationEvent.positionUpdated(updated, ownerIdentity(jwt).userId()));
        return PositionDto.from(updated);
    }

    @DeleteMapping("/{positionId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable Long portfolioId, @PathVariable Long positionId) {
        Position deleted = positionService.delete(ownerIdentity(jwt), portfolioId, positionId);
        eventPublisher.publish(NotificationEvent.positionDeleted(deleted, ownerIdentity(jwt).userId()));
    }
}
