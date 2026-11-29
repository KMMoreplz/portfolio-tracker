package com.mikhail.portfolio.service;

import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.error.PortfolioNotFoundException;
import com.mikhail.portfolio.model.Portfolio;
import com.mikhail.portfolio.repository.PortfolioRepository;
import com.mikhail.portfolio.repository.UserRepository;
import com.mikhail.portfolio.web.CreatePortfolioRequestDto;
import com.mikhail.portfolio.web.UpdatePortfolioRequestDto;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@Transactional
public class PortfolioService {

    public static final String DEFAULT_CURRENCY = "RUB";

    private final PortfolioRepository portfolioRepository;
    private final UserRepository userRepository;

    public PortfolioService(PortfolioRepository portfolioRepository, UserRepository userRepository) {
        this.portfolioRepository = portfolioRepository;
        this.userRepository = userRepository;
    }

    public Portfolio create(OwnerIdentity owner, CreatePortfolioRequestDto dto) {
        long ownerId = requireOwnerId(owner);
        String name = dto.name().trim();
        String baseCurrency = isBlank(dto.baseCurrency()) ? DEFAULT_CURRENCY : dto.baseCurrency();
        return portfolioRepository.insert(ownerId, name, baseCurrency);
    }

    @Transactional(readOnly = true)
    public Portfolio getById(OwnerIdentity owner, Long id) {
        return portfolioRepository.findByIdAndOwnerId(id, requireOwnerId(owner))
                .orElseThrow(() -> new PortfolioNotFoundException(id));
    }

    // Keep the ownership check and the nested mutation in the same transaction.
    @Transactional(propagation = Propagation.MANDATORY)
    public Portfolio lockOwnedPortfolio(OwnerIdentity owner, Long id) {
        return portfolioRepository.findByIdAndOwnerIdForUpdate(id, requireOwnerId(owner))
                .orElseThrow(() -> new PortfolioNotFoundException(id));
    }

    @Transactional(readOnly = true)
    public List<Portfolio> list(OwnerIdentity owner) {
        return portfolioRepository.findByOwnerId(requireOwnerId(owner));
    }

    public Portfolio update(OwnerIdentity owner, Long id, UpdatePortfolioRequestDto dto) {
        long ownerId = requireOwnerId(owner);
        String name = dto.name().trim();
        String baseCurrency = isBlank(dto.baseCurrency()) ? null : dto.baseCurrency();
        return portfolioRepository.update(id, ownerId, name, baseCurrency)
                .orElseThrow(() -> new PortfolioNotFoundException(id));
    }

    public Portfolio delete(OwnerIdentity owner, Long id) {
        return portfolioRepository.deleteByIdAndOwnerId(id, requireOwnerId(owner))
                .orElseThrow(() -> new PortfolioNotFoundException(id));
    }

    private long requireOwnerId(OwnerIdentity owner) {
        return userRepository.findById(owner.userId())
                .filter(user -> user.getEmail().equals(owner.subject()))
                .orElseThrow(InvalidCredentialsException::new)
                .getId();
    }

    public record OwnerIdentity(long userId, String subject) {
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
