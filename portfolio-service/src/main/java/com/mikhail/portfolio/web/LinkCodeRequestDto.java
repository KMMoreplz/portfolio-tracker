package com.mikhail.portfolio.web;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

public record LinkCodeRequestDto(
        @NotBlank @Pattern(regexp = "[0-9]{6}") String code,
        @NotNull @Positive Long chatId,
        @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{43}") String proof
) {
}
