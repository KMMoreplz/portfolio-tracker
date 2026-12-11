package com.mikhail.marketdata.reference;

import com.mikhail.common.marketdata.McftrHistory;
import com.mikhail.common.marketdata.McftrReference;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

@RestController
class McftrReferenceController {
    private final McftrReferenceService service;
    private final McftrHistoryService historyService;

    McftrReferenceController(McftrReferenceService service, McftrHistoryService historyService) {
        this.service = service;
        this.historyService = historyService;
    }

    @GetMapping("/internal/market-reference/mcftr")
    McftrReference reference() {
        var snapshot = service.snapshot();
        return snapshot == null ? McftrReference.unavailable()
                : new McftrReference(true, snapshot.close(), snapshot.changePercent(), snapshot.date().toString(), McftrReference.SOURCE);
    }

    @GetMapping("/internal/market-reference/mcftr/history")
    McftrHistory history(@RequestParam LocalDate from, @RequestParam LocalDate through,
                         @RequestParam(defaultValue = "false") boolean forceRefresh) {
        return historyService.history(from, through, forceRefresh);
    }
}
