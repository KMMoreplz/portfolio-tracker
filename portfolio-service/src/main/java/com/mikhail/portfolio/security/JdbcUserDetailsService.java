package com.mikhail.portfolio.security;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.Locale;

/** Читает учётные записи из таблицы users (пароль хранится в виде BCrypt-хеша). */
@Service
public class JdbcUserDetailsService implements UserDetailsService {

    private final JdbcClient jdbcClient;

    public JdbcUserDetailsService(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    public UserDetails loadUserByUsername(String email) throws UsernameNotFoundException {
        return jdbcClient.sql("SELECT id, email, password_hash FROM users WHERE email = :email")
                .param("email", email.trim().toLowerCase(Locale.ROOT))
                .query((rs, rowNum) -> new SessionUser(rs.getLong("id"), rs.getString("email"),
                        rs.getString("password_hash")))
                .optional()
                .orElseThrow(() -> new UsernameNotFoundException("Пользователь не найден"));
    }
}
