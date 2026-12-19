package com.mikhail.marketdata.provider;

import com.mikhail.common.marketdata.BondCouponSchedule;
import com.mikhail.common.marketdata.BondCouponSchedule.Coupon;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Чтение расписания купонов облигации из публичного API Московской биржи (ISS):
 * {@code GET /iss/statistics/engines/stock/markets/bonds/bondization/{isin}.json}.
 * Используются поля {@code isin}, {@code coupondate}, {@code value}, {@code faceunit}.
 * {@code value_rub}, {@code valueprc} и {@code facevalue} не подменяют отсутствующую сумму купона.
 */
@Component
public class MoexBondCouponProvider {
    public static final String SOURCE_NAME = MoexIssMarketDataProvider.SOURCE_NAME;

    private static final Logger log = LoggerFactory.getLogger(MoexBondCouponProvider.class);
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 20;
    private static final int MAX_RESPONSE_CHARS = 2 * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final RestClient restClient;

    public MoexBondCouponProvider(RestClient moexRestClient) {
        this.restClient = moexRestClient;
    }

    public BondCouponSchedule findCoupons(String isin, LocalDate from, LocalDate through) {
        if (isin == null || !isin.matches("[A-Z]{2}[A-Z0-9]{9}[0-9]")
                || from == null || through == null || from.isAfter(through)) {
            throw new IllegalArgumentException("Некорректные параметры расписания купонов");
        }
        Map<LocalDate, Coupon> byDate = new LinkedHashMap<>();
        String partialReason = null;
        Integer expectedTotal = null;
        int start = 0;
        for (int page = 0; page < MAX_PAGES; page++) {
            String raw;
            try {
                raw = fetchPage(isin, from, through, start);
            } catch (HttpClientErrorException.NotFound notFound) {
                if (page == 0) {
                    return BondCouponSchedule.notFound(isin, SOURCE_NAME, from, through);
                }
                partialReason = "schedule_incomplete";
                break;
            } catch (RestClientException unavailable) {
                log.warn("MOEX ISS bondization недоступен для {} (start={}): {}", isin, start, unavailable.getMessage());
                if (page == 0) {
                    return BondCouponSchedule.unavailable(isin, SOURCE_NAME, from, through, "moex_unavailable");
                }
                partialReason = "schedule_incomplete";
                break;
            }
            if (raw == null || raw.isBlank() || raw.length() > MAX_RESPONSE_CHARS) {
                if (page == 0) {
                    return BondCouponSchedule.unavailable(isin, SOURCE_NAME, from, through, "invalid_response");
                }
                partialReason = "schedule_incomplete";
                break;
            }
            JsonNode root;
            try {
                root = JSON.readTree(raw);
            } catch (RuntimeException invalid) {
                if (page == 0) {
                    return BondCouponSchedule.unavailable(isin, SOURCE_NAME, from, through, "invalid_response");
                }
                partialReason = "schedule_incomplete";
                break;
            }
            JsonNode couponsBlock = root == null ? null : root.get("coupons");
            if (couponsBlock == null || !couponsBlock.isObject()) {
                if (page == 0) {
                    return BondCouponSchedule.unavailable(isin, SOURCE_NAME, from, through, "invalid_response");
                }
                partialReason = "schedule_incomplete";
                break;
            }
            Map<String, Integer> cols = columns(couponsBlock);
            if (!cols.containsKey("isin") || !cols.containsKey("coupondate")
                    || !cols.containsKey("value") || !cols.containsKey("faceunit")) {
                if (page == 0) {
                    return BondCouponSchedule.unavailable(isin, SOURCE_NAME, from, through, "invalid_response");
                }
                partialReason = "schedule_incomplete";
                break;
            }
            List<JsonNode> dataRows = rows(couponsBlock);
            if (dataRows == null) {
                if (page == 0) {
                    return BondCouponSchedule.unavailable(isin, SOURCE_NAME, from, through, "invalid_response");
                }
                partialReason = "schedule_incomplete";
                break;
            }
            for (JsonNode row : dataRows) {
                if (!row.isArray()) {
                    partialReason = firstReason(partialReason, "invalid_row");
                    continue;
                }
                String rowIsin = textAt(row, cols, "isin");
                if (!isin.equals(rowIsin)) {
                    partialReason = firstReason(partialReason, "identity_mismatch");
                    continue;
                }
                LocalDate couponDate = dateAt(row, cols, "coupondate");
                if (couponDate == null) {
                    partialReason = firstReason(partialReason, "invalid_row");
                    continue;
                }
                if (couponDate.isBefore(from) || couponDate.isAfter(through)) {
                    continue;
                }
                String amountReason = null;
                BigDecimal amount = decimalAt(row, cols, "value");
                if (amount != null && amount.signum() < 0) {
                    amount = null;
                    amountReason = "invalid_amount";
                    partialReason = firstReason(partialReason, "invalid_amount");
                }
                String currency = normalizeCurrency(textAt(row, cols, "faceunit"));
                if (currency.isEmpty() || !currency.matches("[A-Z]{3}")) {
                    currency = null;
                }
                if (amountReason == null && amount == null) {
                    amountReason = "unknown_amount";
                    partialReason = firstReason(partialReason, "unknown_amount");
                } else if (amountReason == null && currency == null) {
                    amountReason = "unknown_currency";
                    partialReason = firstReason(partialReason, "unknown_currency");
                }
                Coupon candidate = new Coupon(isin, couponDate, amount == null ? null : formatMoney(amount), currency, amountReason);
                Coupon existing = byDate.get(couponDate);
                if (existing == null) {
                    byDate.put(couponDate, candidate);
                } else if (!sameEconomicData(existing, candidate)) {
                    byDate.put(couponDate, new Coupon(isin, couponDate, null, null, "conflicting_coupon_data"));
                    partialReason = firstReason(partialReason, "conflicting_coupon_data");
                }
            }
            CursorInfo cursor = parseCursor(root.get("coupons.cursor"), start);
            if (cursor.state() == CursorState.INVALID) {
                if (page == 0 && byDate.isEmpty()) {
                    return BondCouponSchedule.unavailable(isin, SOURCE_NAME, from, through, "invalid_response");
                }
                partialReason = firstReason(partialReason, "schedule_incomplete");
                break;
            }
            if (cursor.state() == CursorState.VALID) {
                if (expectedTotal == null) {
                    expectedTotal = cursor.total();
                } else if (expectedTotal != cursor.total()) {
                    partialReason = firstReason(partialReason, "schedule_incomplete");
                    break;
                }
                if (dataRows.size() > cursor.pageSize() || start + dataRows.size() > cursor.total()) {
                    partialReason = firstReason(partialReason, "schedule_incomplete");
                    break;
                }
            }
            start += dataRows.size();
            if (cursor.state() == CursorState.VALID && dataRows.isEmpty() && start < cursor.total()) {
                partialReason = firstReason(partialReason, "schedule_incomplete");
                break;
            }
            boolean hasMore = cursor.state() == CursorState.VALID ? start < cursor.total() : dataRows.size() >= PAGE_SIZE;
            if (!hasMore) {
                break;
            }
            if (page == MAX_PAGES - 1) {
                partialReason = firstReason(partialReason, "schedule_incomplete");
            }
        }
        List<Coupon> sorted = byDate.values().stream()
                .sorted(Comparator.comparing(Coupon::couponDate))
                .toList();
        String status = partialReason == null ? BondCouponSchedule.STATUS_AVAILABLE : BondCouponSchedule.STATUS_PARTIAL;
        return new BondCouponSchedule(isin, status, SOURCE_NAME, from, through, sorted, partialReason);
    }

    private String fetchPage(String isin, LocalDate from, LocalDate through, int start) {
        return restClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("statistics/engines/stock/markets/bonds/bondization/{isin}.json")
                        .queryParam("iss.meta", "off")
                        .queryParam("iss.only", "coupons,coupons.cursor")
                        .queryParam("from", from.toString())
                        .queryParam("till", through.toString())
                        .queryParam("start", String.valueOf(start))
                        .queryParam("limit", String.valueOf(PAGE_SIZE))
                        .build(isin))
                .retrieve()
                .body(String.class);
    }

    private static boolean sameEconomicData(Coupon left, Coupon right) {
        return Objects.equals(left.isin(), right.isin())
                && Objects.equals(left.couponDate(), right.couponDate())
                && Objects.equals(left.amountPerBond(), right.amountPerBond())
                && Objects.equals(left.currency(), right.currency())
                && Objects.equals(left.reason(), right.reason());
    }

    private static String firstReason(String current, String next) {
        return current != null ? current : next;
    }

    private static String formatMoney(BigDecimal value) {
        BigDecimal normalized = value.stripTrailingZeros();
        if (normalized.signum() == 0) {
            return "0.00";
        }
        return normalized.scale() < 2
                ? normalized.setScale(2, RoundingMode.UNNECESSARY).toPlainString()
                : normalized.toPlainString();
    }

    private enum CursorState { ABSENT, VALID, INVALID }

    private record CursorInfo(CursorState state, int total, int pageSize) {
        static final CursorInfo ABSENT = new CursorInfo(CursorState.ABSENT, 0, 0);
        static final CursorInfo INVALID = new CursorInfo(CursorState.INVALID, 0, 0);
    }

    private static CursorInfo parseCursor(JsonNode cursor, int expectedStart) {
        if (cursor == null || cursor.isMissingNode() || cursor.isNull()) {
            return CursorInfo.ABSENT;
        }
        if (!cursor.isObject()) {
            return CursorInfo.INVALID;
        }
        Map<String, Integer> cols = columns(cursor);
        if (!cols.containsKey("INDEX") || !cols.containsKey("TOTAL") || !cols.containsKey("PAGESIZE")) {
            return CursorInfo.INVALID;
        }
        List<JsonNode> dataRows = rows(cursor);
        if (dataRows == null || dataRows.size() != 1 || !dataRows.getFirst().isArray()) {
            return CursorInfo.INVALID;
        }
        JsonNode row = dataRows.getFirst();
        Integer idx = exactIntAt(row, cols, "INDEX");
        Integer total = exactIntAt(row, cols, "TOTAL");
        Integer ps = exactIntAt(row, cols, "PAGESIZE");
        if (idx == null || total == null || ps == null
                || idx != expectedStart || ps <= 0 || total < 0 || total < expectedStart) {
            return CursorInfo.INVALID;
        }
        return new CursorInfo(CursorState.VALID, total, ps);
    }

    private static Integer exactIntAt(JsonNode row, Map<String, Integer> columns, String column) {
        Integer index = columns.get(column);
        if (index == null || index >= row.size()) {
            return null;
        }
        JsonNode cell = row.get(index);
        if (cell == null || cell.isNull() || !cell.isNumber()) {
            return null;
        }
        try {
            return cell.decimalValue().stripTrailingZeros().intValueExact();
        } catch (ArithmeticException invalid) {
            return null;
        }
    }

    private static Map<String, Integer> columns(JsonNode block) {
        Map<String, Integer> result = new HashMap<>();
        JsonNode columnNode = block.get("columns");
        if (columnNode == null || !columnNode.isArray()) {
            return result;
        }
        for (int index = 0; index < columnNode.size(); index++) {
            result.put(columnNode.get(index).asText(), index);
        }
        return result;
    }

    private static List<JsonNode> rows(JsonNode block) {
        JsonNode data = block.get("data");
        if (data == null || !data.isArray()) {
            return null;
        }
        List<JsonNode> result = new ArrayList<>();
        data.forEach(result::add);
        return result;
    }

    private static BigDecimal decimalAt(JsonNode row, Map<String, Integer> columns, String column) {
        Integer index = columns.get(column);
        if (index == null || index >= row.size()) {
            return null;
        }
        JsonNode cell = row.get(index);
        if (cell == null || cell.isNull() || !cell.isNumber()) {
            return null;
        }
        return cell.decimalValue();
    }

    private static String textAt(JsonNode row, Map<String, Integer> columns, String column) {
        Integer index = columns.get(column);
        if (index == null || index >= row.size()) {
            return "";
        }
        JsonNode cell = row.get(index);
        return cell == null || cell.isNull() ? "" : cell.asText("");
    }

    private static LocalDate dateAt(JsonNode row, Map<String, Integer> columns, String column) {
        String text = textAt(row, columns, column);
        if (text.length() < 10) {
            return null;
        }
        try {
            return LocalDate.parse(text.substring(0, 10));
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static String normalizeCurrency(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim().toUpperCase(java.util.Locale.ROOT);
        return "SUR".equals(trimmed) ? "RUB" : trimmed;
    }
}
