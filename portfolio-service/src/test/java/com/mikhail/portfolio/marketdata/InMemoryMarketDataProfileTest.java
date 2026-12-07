package com.mikhail.portfolio.marketdata;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.junit.jupiter.api.Assertions.assertEquals;

class InMemoryMarketDataProfileTest {
    @ParameterizedTest
    @CsvSource({"dev,0", "prod,0", "test,1", "ledger-demo,1"})
    void demoPricingIsOnlyRegisteredInExplicitSyntheticProfiles(String profile, int expectedBeans) {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles(profile);
            context.register(InMemoryMarketDataProvider.class);
            context.refresh();
            assertEquals(expectedBeans, context.getBeansOfType(InMemoryMarketDataProvider.class).size());
        }
    }
}
