package com.mikhail.portfolio.web;

import com.mikhail.portfolio.security.SessionUser;
import com.mikhail.portfolio.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @GetMapping("/csrf")
    public ResponseEntity<CsrfResponse> csrf(CsrfToken csrf) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new CsrfResponse(csrf.getHeaderName(), csrf.getToken()));
    }

    @PostMapping("/register")
    public ResponseEntity<AuthenticatedUserDto> register(@Valid @RequestBody RegisterRequestDto dto) {
        return ResponseEntity.created(URI.create("/api/auth/me")).body(authService.register(dto));
    }

    @GetMapping("/me")
    public AuthenticatedUserDto me(@AuthenticationPrincipal SessionUser user) {
        return authService.currentUser(PortfolioPrincipal.ownerIdentity(user));
    }

    public record CsrfResponse(String headerName, String token) {}
}
