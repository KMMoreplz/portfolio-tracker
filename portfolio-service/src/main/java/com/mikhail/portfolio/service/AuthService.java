package com.mikhail.portfolio.service;

import com.mikhail.portfolio.error.InvalidCredentialsException;
import com.mikhail.portfolio.error.UserAlreadyExistsException;
import com.mikhail.portfolio.model.User;
import com.mikhail.portfolio.repository.UserRepository;
import com.mikhail.portfolio.service.PortfolioService.OwnerIdentity;
import com.mikhail.portfolio.web.AuthenticatedUserDto;
import com.mikhail.portfolio.web.RegisterRequestDto;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

@Service
public class AuthService {
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
    }

    /** Registration creates an account; login is handled by Spring Security. */
    @Transactional
    public AuthenticatedUserDto register(RegisterRequestDto dto) {
        String email = dto.email().trim().toLowerCase(Locale.ROOT);
        if (userRepository.existsByEmail(email)) {
            throw new UserAlreadyExistsException(email);
        }
        User user = userRepository.insert(email, passwordEncoder.encode(dto.password()));
        return new AuthenticatedUserDto(user.getId(), user.getEmail());
    }

    public AuthenticatedUserDto currentUser(OwnerIdentity identity) {
        User user = userRepository.findById(identity.userId())
                .filter(row -> row.getEmail().equals(identity.subject()))
                .orElseThrow(InvalidCredentialsException::new);
        return new AuthenticatedUserDto(user.getId(), user.getEmail());
    }
}
