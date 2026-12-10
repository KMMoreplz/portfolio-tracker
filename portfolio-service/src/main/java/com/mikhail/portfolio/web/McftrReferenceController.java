package com.mikhail.portfolio.web;

import com.mikhail.common.marketdata.McftrReference;
import com.mikhail.portfolio.marketdata.MarketDataClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class McftrReferenceController {
    private final MarketDataClient market;
    public McftrReferenceController(MarketDataClient market) { this.market = market; }

    @GetMapping("/api/market-reference/mcftr")
    public McftrReference reference() { return market.mcftrReference(); }
}
