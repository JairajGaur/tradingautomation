package com.trading.webull;

import com.fasterxml.jackson.databind.JsonNode;
import com.trading.broker.BrokerResponse;
import com.trading.broker.OptionClosingBroker;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/** Option execution uses the existing signed transport and unified order endpoint. */
@Component
@ConditionalOnProperty(name = "broker.provider", havingValue = "webull", matchIfMissing = true)
public class WebullOptionClosingBroker implements OptionClosingBroker {
    private final WebullV3Client client;
    public WebullOptionClosingBroker(WebullV3Client client) { this.client = client; }
    public String accountId() {
        String id = client.resolveAccountId();
        if (id == null || id.isBlank()) throw new IllegalStateException("Account unavailable");
        return id;
    }
    static JsonNode checked(BrokerResponse response) {
        if (!response.success() || response.body() == null) throw new IllegalStateException("Broker request failed: " + response.statusCode());
        return response.body();
    }
    static String required(JsonNode n, String field) {
        String s = n.path(field).asText("");
        if (s.isBlank()) throw new IllegalStateException("Missing broker field: " + field);
        return s;
    }
    static Contract contract(JsonNode leg, boolean holding) {
        String type = required(leg, "option_type");
        if (!Set.of("CALL", "PUT").contains(type)) throw new IllegalStateException("Unknown option type");
        BigDecimal strike = new BigDecimal(required(leg, holding ? "option_exercise_price" : "strike_price"));
        if (strike.signum() <= 0) throw new IllegalStateException("Invalid option strike");
        return new Contract(required(leg, "symbol"), LocalDate.parse(required(leg, "option_expire_date")), type, strike);
    }
    private static BigDecimal optionalPrice(JsonNode row, String field) {
        try {
            String value = row.path(field).asText("");
            return value.isBlank() ? null : new BigDecimal(value);
        } catch (NumberFormatException ignored) { return null; }
    }
    public List<Position> positions(String account) {
        JsonNode root = checked(client.positions(account, 100, null));
        JsonNode rows = root.isArray() ? root : root.get("holdings");
        if (rows == null || !rows.isArray()) throw new IllegalStateException("Invalid positions response");
        // This endpoint documents an unpaginated array. Never accept an explicitly truncated wrapper.
        if (root.path("has_more").asBoolean() || !root.path("pagination_key").asText("").isBlank())
            throw new IllegalStateException("Incomplete position snapshot");
        Map<String, Position> positions = new LinkedHashMap<>();
        for (JsonNode row : rows) {
            if (!"OPTION".equals(required(row, "instrument_type"))) continue;
            JsonNode legs = row.path("legs");
            if (!legs.isArray() || legs.isEmpty()) throw new IllegalStateException("Option legs unavailable");
            for (JsonNode leg : legs) {
                Contract c = contract(leg, true);
                // SINGLE position quantity is total held; leg quantity can be only available-to-trade.
                int qty = new BigDecimal(required(legs.size() == 1 ? row : leg, "quantity")).intValueExact();
                if (qty == 0) continue;
                Position previous = positions.get(c.key());
                // Group prices describe the entire spread, not each leg. Never assign them to individual legs.
                JsonNode prices = legs.size() == 1 ? row : leg;
                BigDecimal cost = optionalPrice(prices, "cost_price");
                BigDecimal last = optionalPrice(prices, "last_price");
                // Multiple lots with no reliable combined cost basis must not trigger a price exit.
                positions.put(c.key(), new Position(c, Math.addExact(qty, previous == null ? 0 : previous.quantity()),
                        previous == null ? cost : null, previous == null ? last : null));
            }
        }
        return positions.values().stream().filter(p -> p.quantity() != 0).toList();
    }
    public List<Order> openOrders(String account) {
        List<Order> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String cursor = null;
        do {
            JsonNode root = checked(client.openOrders(account, 100, cursor));
            JsonNode data = root.path("data");
            if (!data.isArray()) throw new IllegalStateException("Invalid open orders response");
            for (JsonNode group : data) {
                JsonNode orders = group.path("orders");
                if (!orders.isArray()) throw new IllegalStateException("Invalid order group");
                for (JsonNode order : orders) {
                    if (!"OPTION".equals(required(order, "instrument_type"))) continue;
                    JsonNode legs = order.path("legs");
                    if (!legs.isArray() || legs.isEmpty()) throw new IllegalStateException("Missing order legs");
                    for (JsonNode leg : legs) out.add(new Order(required(order, "client_order_id"), contract(leg, false),
                            required(order, "status"), required(order, "order_type"), order.path("side").asText(null),
                            optionalPrice(order, "stop_price"), order.path("combo_type").asText(group.path("combo_type").asText(null)),
                            legs.size() == 1 && "SINGLE".equals(order.path("option_strategy").asText("SINGLE")),
                            order.path("position_intent").asText(null)));
                }
            }
            cursor = root.path("pagination_key").asText("");
            if (!cursor.isBlank() && !seen.add(cursor)) throw new IllegalStateException("Repeated order cursor");
        } while (!cursor.isBlank());
        return out;
    }
    private static JsonNode matchingOrder(JsonNode root, String clientId) {
        JsonNode orders = root.path("orders");
        if (!orders.isArray()) throw new IllegalStateException("Invalid order detail");
        JsonNode match = null;
        for (JsonNode order : orders) {
            if (!clientId.equals(order.path("client_order_id").asText())) continue;
            if (match != null) throw new IllegalStateException("Ambiguous order detail");
            match = order;
        }
        if (match == null) throw new IllegalStateException("Order detail does not include requested ID");
        return match;
    }
    public String orderStatus(String account, String clientId) {
        JsonNode root = checked(client.get("/trading/orders/get", Map.of("account_id", account, "client_order_id", clientId)));
        return required(matchingOrder(root, clientId), "status");
    }
    public void close(String account, Position position, String clientId) {
        Contract c = position.contract();
        String side = position.quantity() > 0 ? "SELL" : "BUY";
        String quantity = String.valueOf(Math.absExact(position.quantity()));
        Map<String, Object> leg = Map.of("symbol", c.symbol(), "option_type", c.type(), "strike_price", c.strike().toPlainString(),
                "option_expire_date", c.expiry().toString(), "instrument_type", "OPTION", "market", "US", "side", side, "quantity", quantity);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("client_order_id", clientId); body.put("combo_type", "NORMAL"); body.put("option_strategy", "SINGLE");
        body.put("instrument_type", "OPTION"); body.put("market", "US"); body.put("symbol", c.symbol());
        body.put("side", side); body.put("position_intent", side + "_TO_CLOSE"); body.put("quantity", quantity);
        body.put("order_type", "MARKET"); body.put("time_in_force", "DAY"); body.put("entrust_type", "QTY");
        body.put("support_trading_session", "CORE"); body.put("legs", List.of(leg));
        BrokerResponse response = client.placeOrder(account, body);
        // Explicit validation/auth/rate-limit rejection is retryable with a fresh snapshot.
        // Duplicate-ID responses and server/transport errors are ambiguous; reconcile by ID.
        if (!response.success() && response.statusCode() >= 400 && response.statusCode() < 500
                && response.statusCode() != 409
                && !String.valueOf(response.rawBody()).toLowerCase(Locale.ROOT).contains("duplicate"))
            throw new Rejected("Order rejected: HTTP " + response.statusCode());
        checked(response);
    }
    public void moveStopToBreakeven(String account, Position position, Order order, BigDecimal target) {
        if (target == null || target.signum() <= 0 || !order.isClosingStop(position))
            throw new IllegalArgumentException("Breakeven requires a matching single-leg closing stop");
        // Refresh order detail before modifying: the open-order listing may be delayed.
        JsonNode root = checked(client.get("/trading/orders/get", Map.of("account_id", account, "client_order_id", order.clientId())));
        JsonNode current = matchingOrder(root, order.clientId());
        JsonNode legs = current.path("legs");
        if (!order.clientId().equals(required(current, "client_order_id")) || !legs.isArray() || legs.size() != 1)
            throw new IllegalStateException("Stop identity changed");
        Order fresh = new Order(order.clientId(), contract(legs.get(0), false), required(current, "status"), required(current, "order_type"),
                required(current, "side"), optionalPrice(current, "stop_price"), current.path("combo_type").asText(order.comboType()),
                "SINGLE".equals(current.path("option_strategy").asText("SINGLE")), current.path("position_intent").asText(null));
        if (!fresh.isClosingStop(position) || !Set.of("SUBMITTED", "PENDING", "PARTIAL_FILLED", "WORKING").contains(fresh.status()))
            throw new IllegalStateException("Stop is no longer an active matching closing order");
        if (fresh.protectsAtLeast(position, target)) return;
        // Only the trigger price changes. No cancel/recreate, quantity, TP or limit-price edits.
        Map<String, Object> modification = new LinkedHashMap<>();
        modification.put("client_order_id", order.clientId());
        modification.put("stop_price", target.toPlainString());
        checked(client.post("/trading/orders/replace", null, Map.of("account_id", account, "modify_orders", List.of(modification))));
    }
    public void cancel(String account, String clientId) {
        checked(client.post("/trading/orders/cancel", null, Map.of("account_id", account, "client_order_id", clientId)));
    }
}
