package com.mikhail.portfolio.service;

import com.mikhail.portfolio.error.PositionAlreadyExistsException;
import com.mikhail.portfolio.error.PositionNotFoundException;
import com.mikhail.portfolio.model.Position;
import com.mikhail.portfolio.repository.PositionRepository;
import com.mikhail.portfolio.service.PortfolioService.OwnerIdentity;
import com.mikhail.portfolio.web.CreatePositionRequestDto;
import com.mikhail.portfolio.web.UpdatePositionRequestDto;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@Transactional
public class PositionService {

    private final PortfolioService portfolioService;
    private final PositionRepository positionRepository;

    public PositionService(PortfolioService portfolioService, PositionRepository positionRepository) {
        this.portfolioService = portfolioService;
        this.positionRepository = positionRepository;
    }

    @Transactional(readOnly = true)
    public List<Position> listByPortfolio(OwnerIdentity owner, Long portfolioId) {
        portfolioService.getById(owner, portfolioId);
        return positionRepository.findByPortfolioId(portfolioId);
    }

    @Transactional(readOnly = true)
    public Position get(OwnerIdentity owner, Long portfolioId, Long positionId) {
        portfolioService.getById(owner, portfolioId);
        return positionRepository.findById(portfolioId, positionId)
                .orElseThrow(() -> new PositionNotFoundException(portfolioId, positionId));
    }

    public Position add(OwnerIdentity owner, Long portfolioId, CreatePositionRequestDto dto) {
        portfolioService.lockOwnedPortfolio(owner, portfolioId);
        String ticker = dto.ticker().trim();
        String currency = isBlank(dto.currency()) ? PortfolioService.DEFAULT_CURRENCY : dto.currency();
        try {
            return positionRepository.insert(portfolioId, ticker, dto.instrumentName(),
                    dto.quantity(), dto.averagePrice(), currency);
        } catch (DuplicateKeyException e) {
            throw new PositionAlreadyExistsException(portfolioId, ticker);
        }
    }

    public Position update(OwnerIdentity owner, Long portfolioId, Long positionId, UpdatePositionRequestDto dto) {
        portfolioService.lockOwnedPortfolio(owner, portfolioId);
        Position current = positionRepository.findById(portfolioId, positionId)
                .orElseThrow(() -> new PositionNotFoundException(portfolioId, positionId));
        String instrumentName = dto.instrumentName() != null ? dto.instrumentName() : current.getInstrumentName();
        String currency = isBlank(dto.currency()) ? current.getCurrency() : dto.currency();
        return positionRepository.update(portfolioId, positionId, instrumentName,
                        dto.quantity(), dto.averagePrice(), currency)
                .orElseThrow(() -> new PositionNotFoundException(portfolioId, positionId));
    }

    public Position delete(OwnerIdentity owner, Long portfolioId, Long positionId) {
        portfolioService.lockOwnedPortfolio(owner, portfolioId);
        Position deleted = positionRepository.findById(portfolioId, positionId)
                .orElseThrow(() -> new PositionNotFoundException(portfolioId, positionId));
        if (!positionRepository.delete(portfolioId, positionId)) {
            throw new PositionNotFoundException(portfolioId, positionId);
        }
        return deleted;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
