package com.mikhail.marketdata.reference;

import com.mikhail.common.marketdata.McftrReference;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class McftrReferenceController {
    private final McftrReferenceService service;

    McftrReferenceController(McftrReferenceService service) { this.service = service; }

    @GetMapping("/internal/market-reference/mcftr")
    McftrReference reference() {
        var snapshot = service.snapshot();
        return snapshot == null ? McftrReference.unavailable()
                : new McftrReference(true, snapshot.close(), snapshot.changePercent(), snapshot.date().toString(), McftrReference.SOURCE);
    }
}
