package com.trading.option.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.trading.broker.BrokerResponse;
import com.trading.option.OptionContract;
import com.trading.webull.WebullV3Client;
import java.math.BigDecimal;
import java.util.*;

/** Keep option legs out of the EQUITY-only OrderRequest translator. */
final class WebullOptionOrders extends OptionBroker {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(WebullOptionOrders.class);
    private final WebullV3Client client;
    private final String account;
    // This adapter is scoped to one reconciliation cycle. Webull assigns its own
    // group ID. All legs of a ticket must consistently identify the same group.
    private final Map<String,String> groups=new HashMap<>();
    // The ledger's open option contracts. Holdings and orders on these are the engine's own.
    private final java.util.function.Supplier<Set<String>> known;
    WebullOptionOrders(WebullV3Client client, String account) {
        this(client,account,Set::of);
    }
    WebullOptionOrders(WebullV3Client client, String account, java.util.function.Supplier<Set<String>> known) {
        this.client = client;
        this.account = account;
        this.known = known;
    }
    @Override boolean supportsIndependentAddons() { return true; }

    private static Map<String,Object> legOrder(OptionContract c, String id, String role, BigDecimal price, int contracts) {
        boolean buy = role.equals("MASTER");
        boolean stop = role.equals("STOP_LOSS");
        String side = buy ? "BUY" : "SELL";
        String quantity=Integer.toString(Math.max(contracts,1));
        var leg = Map.of("side", side, "quantity", quantity, "symbol", c.underlying(),
                "market", "US", "instrument_type", "OPTION", "option_type", c.type().name(),
                "strike_price", c.strike().toPlainString(), "option_expire_date", c.expiry().toString());
        Map<String,Object> order = new LinkedHashMap<>();
        order.put("client_order_id", id);
        order.put("combo_type", role);
        order.put("symbol", c.underlying());
        order.put("instrument_type", "OPTION");
        order.put("option_strategy", "SINGLE");
        order.put("market", "US");
        order.put("side", side);
        order.put("quantity", quantity);
        order.put("entrust_type", "QTY");
        order.put("time_in_force", "DAY");
        order.put("order_type", stop ? "STOP_LOSS" : "LIMIT");
        order.put(stop ? "stop_price" : "limit_price", price.toPlainString());
        order.put("position_intent", buy ? "BUY_TO_OPEN" : "SELL_TO_CLOSE");
        order.put("legs", List.of(leg));
        return order;
    }

    static List<Map<String,Object>> bracket(Ticket t) {
        var p = t.plan();
        var c = OptionContract.parse(p.symbol());
        return List.of(legOrder(c, t.entry(), "MASTER", p.limit(), t.contracts()),
                legOrder(c, t.target(), "STOP_PROFIT", p.target(), t.contracts()),
                legOrder(c, t.stop(), "STOP_LOSS", p.stop(), t.contracts()));
    }

    private void write(String operation, Map<String,Object> payload) {
        var body = new LinkedHashMap<>(payload);
        body.put("account_id", account);
        BrokerResponse response = client.post("/trading/orders/" + operation, null, body);
        if (!response.success() || response.body() == null || response.body().isNull()
                || response.body().hasNonNull("error_code") || response.body().path("success").asText().equals("false")) {
            LOG.error("Options {} acknowledgement failed (HTTP {}). Reconcile with broker before retrying",
                    operation, response.statusCode());
            throw new IllegalStateException("Broker acknowledgement missing or negative; reconcile before proceeding");
        }
    }

    // The equity holdings mapper drops signed positions. Inspect the raw first page and
    // refuse to trade on ambiguous, truncated or unrecognised snapshots.
    private static JsonNode rows(BrokerResponse response, String field) {
        if (!response.success() || response.body() == null) throw new IllegalStateException("No account snapshot");
        JsonNode root = response.body();
        if (root.path("has_next").asBoolean() || root.path("has_more").asBoolean()
                || !root.path("pagination_key").asText("").isBlank())
            throw new IllegalStateException("Incomplete account snapshot");
        if (root.hasNonNull("error_code") || root.path("success").asText().equals("false"))
            throw new IllegalStateException("Account snapshot reports an error");
        JsonNode rows = root.has(field) ? root.path(field) : root;
        // Webull v3 open-orders/list returns a data array, including when empty.
        // Reject conflicting wrappers rather than choosing a potentially empty one.
        if ("orders".equals(field) && root.has("data")) {
            if (root.has(field)) throw new IllegalStateException("Ambiguous open orders snapshot");
            rows=root.path("data");
        }
        if (!rows.isArray() || rows.size() >= 100) throw new IllegalStateException("Unknown account snapshot");
        return rows;
    }
    private void checkExposure(BrokerResponse response, String field, OptionContract contract) {
        for (var row : rows(response, field)) {
            String symbol = row.path("symbol").asText("").replace(" ", "");
            if (symbol.isBlank() || symbol.equals(contract.underlying())
                    || symbol.matches(contract.underlying() + "[0-9]{6}[CP][0-9]{8}"))
                throw new IllegalStateException("Existing or ambiguous exposure");
        }
    }
    /** OCC symbol of a single-leg option row; malformed or multi-leg rows fail closed. */
    private static String rowContract(JsonNode row, String underlying, String strikeKey) {
        var legs=row.path("legs");
        if (!"SINGLE".equals(row.path("option_strategy").asText()) || !legs.isArray() || legs.size()!=1)
            throw new IllegalStateException("Existing or ambiguous exposure");
        var leg=legs.get(0);
        if (!underlying.equals(leg.path("symbol").asText()) || !leg.hasNonNull(strikeKey)
                || !leg.hasNonNull("option_expire_date") || !leg.hasNonNull("option_type")
                || leg.has("option_contract_multiplier") && leg.path("option_contract_multiplier").asInt()!=100)
            throw new IllegalStateException("Existing or ambiguous exposure");
        try {
            return OptionContract.of(underlying, java.time.LocalDate.parse(leg.path("option_expire_date").asText()),
                    OptionContract.Type.valueOf(leg.path("option_type").asText()), number(leg,strikeKey), null).occSymbol();
        } catch (RuntimeException malformed) { throw new IllegalStateException("Existing or ambiguous exposure"); }
    }
    private void checkAddonExposure(BrokerResponse response, String field, String strikeKey,
                                    OptionContract contract, Set<String> own) {
        for (var row : rows(response, field)) {
            String symbol = row.path("symbol").asText("").replace(" ", "");
            String occ;
            if (symbol.isBlank()) throw new IllegalStateException("Existing or ambiguous exposure");
            if (symbol.matches(contract.underlying() + "[0-9]{6}[CP][0-9]{8}")) occ = symbol;
            else if (symbol.equals(contract.underlying())) {
                // Shares or any non-option row on the underlying always block.
                if (row.has("instrument_type") && !"OPTION".equals(row.path("instrument_type").asText()))
                    throw new IllegalStateException("Existing or ambiguous exposure");
                occ = rowContract(row, contract.underlying(), strikeKey);
            } else continue;
            if (occ.equals(contract.occSymbol()) || !own.contains(occ))
                throw new IllegalStateException("Existing or ambiguous exposure");
        }
    }
    @Override void checkAddonExposure(OptionContract contract, Set<String> own) {
        if (own.contains(contract.occSymbol())) throw new IllegalStateException("Contract already open");
        checkAddonExposure(client.positions(account,100,null), "holdings", "option_exercise_price", contract, own);
        checkAddonExposure(client.openOrders(account,100,null), "orders", "strike_price", contract, own);
    }

    void checkExposure(OptionContract contract) {
        checkExposure(client.positions(account,100,null), "holdings", contract);
        checkExposure(client.openOrders(account,100,null), "orders", contract);
    }

    void place(Ticket t) {
        write("place", Map.of("client_combo_order_id", t.group(), "new_orders", bracket(t)));
    }

    private static BigDecimal number(JsonNode node, String key) {
        return node.hasNonNull(key) ? new BigDecimal(node.get(key).asText()) : null;
    }

    private static boolean qty(JsonNode row,String key,String alternate,int expected) {
        var a=number(row,key);
        var b=number(row,alternate);
        var want=BigDecimal.valueOf(Math.max(expected,1));
        return (a!=null || b!=null) && (a==null || want.compareTo(a)==0)
                && (b==null || want.compareTo(b)==0);
    }

    private static JsonNode singleOption(JsonNode row,OptionContract c,String strikeKey) {
        var legs=row.path("legs");
        if (!"SINGLE".equals(row.path("option_strategy").asText()) || !legs.isArray() || legs.size()!=1)
            throw new IllegalStateException("Expected a single option");
        var leg=legs.get(0);
        if (!c.underlying().equals(leg.path("symbol").asText())
                || !c.type().name().equals(leg.path("option_type").asText())
                || !c.expiry().toString().equals(leg.path("option_expire_date").asText())
                || !leg.hasNonNull(strikeKey) || c.strike().compareTo(number(leg,strikeKey))!=0
                || leg.has("option_contract_multiplier") && leg.path("option_contract_multiplier").asInt()!=100)
            throw new IllegalStateException("Option contract mismatch");
        return leg;
    }

    Detail read(Ticket t, String id) {
        return detail(t,id,false);
    }

    Detail readClose(Ticket t, String id) {
        return detail(t,id,true);
    }

    private Detail detail(Ticket t, String id, boolean closing) {
        var response = client.get("/trading/orders/get", Map.of("account_id", account, "client_order_id", id));
        if (!response.success() || response.body() == null) throw new IllegalStateException("Order inquiry failed");
        JsonNode root = response.body();
        if (root.has("data")) root = root.get("data");
        if (!closing && root.hasNonNull("client_combo_order_id") && !t.group().equals(root.path("client_combo_order_id").asText()))
            throw new IllegalStateException("Unexpected order group");
        for (var row : root.path("orders")) {
            if (!id.equals(row.path("client_order_id").asText())) continue;
            var c=OptionContract.parse(t.plan().symbol());
            String side=id.equals(t.entry()) ? "BUY" : "SELL";
            String role=row.path("combo_type").asText(root.path("combo_type").asText());
            if (!c.underlying().equals(row.path("symbol").asText()) || !side.equals(row.path("side").asText())
                    || !qty(row,"quantity","total_quantity",t.contracts()) || !"OPTION".equals(row.path("instrument_type").asText())
                    || root.hasNonNull("client_order_id") && !id.equals(root.path("client_order_id").asText())
                    || root.hasNonNull("combo_type") && !role.equals(root.path("combo_type").asText()))
                throw new IllegalStateException("Order identity mismatch");
            if (!closing && !role.equals(id.equals(t.entry()) ? "MASTER" : id.equals(t.stop()) ? "STOP_LOSS" : "STOP_PROFIT"))
                throw new IllegalStateException("Wrong order leg");
            if (closing && !"NORMAL".equals(role)) throw new IllegalStateException("Wrong close role");
            String legId=null;
            if (row.has("legs") || !root.hasNonNull("client_combo_order_id")) {
                var leg=singleOption(row,c,"strike_price");
                legId=leg.path("id").asText("");
                if (!side.equals(leg.path("side").asText()) || !qty(leg,"quantity","total_quantity",t.contracts()))
                    throw new IllegalStateException("Order leg mismatch");
            }
            if (!closing) {
                String clientGroup=row.path("client_combo_order_id").asText(root.path("client_combo_order_id").asText(""));
                String brokerGroup=row.path("combo_order_id").asText(root.path("combo_order_id").asText(""));
                if ((!clientGroup.isBlank() && !clientGroup.equals(t.group()))
                        || root.hasNonNull("combo_order_id") && !brokerGroup.equals(root.path("combo_order_id").asText())
                        || (clientGroup.isBlank() && brokerGroup.isBlank()))
                    throw new IllegalStateException("Missing or mismatched order group");
                String identity=brokerGroup.isBlank() ? "client:"+clientGroup : "broker:"+brokerGroup;
                if (!identity.equals(groups.computeIfAbsent(t.group(),key->identity)))
                    throw new IllegalStateException("Mixed broker groups");
            }
            return new Detail(row.path("order_id").asText(""), row.path("status").asText(row.path("order_status").asText()),
                    number(row, id.equals(t.stop()) ? "stop_price" : "limit_price"),
                    number(row, "filled_quantity"), row.path("combo_type").asText(root.path("combo_type").asText()),
                    row.hasNonNull("filled_price") ? number(row,"filled_price") : number(row,"avg_fill_price"),legId);
        }
        throw new IllegalStateException("Order not yet confirmed by broker");
    }

    void cancelPending(Ticket t) {
        Detail master = read(t,t.entry());
        if (!master.working() || !"MASTER".equals(master.role()))
            throw new IllegalStateException("Only an unfilled working entry may be cancelled");
        write("cancel", Map.of("client_order_id", t.entry()));
    }

    void cancelLeg(String id) {
        write("cancel", Map.of("client_order_id",id));
    }

    void closeLong(Ticket ticket, String closeId) {
        var contract=OptionContract.parse(ticket.plan().symbol());
        var order=legOrder(contract,closeId,"NORMAL",BigDecimal.ZERO,ticket.contracts());
        order.remove("limit_price");
        order.put("order_type","MARKET");
        write("place",Map.of("new_orders",List.of(order)));
    }

    private static long filledTime(JsonNode row) {
        var value=row.path("filled_time").asText(row.path("filled_at").asText(""));
        if(value.matches("[0-9]{13}")) return Long.parseLong(value)/1000;
        if(value.matches("[0-9]{10}")) return Long.parseLong(value);
        return java.time.Instant.parse(value).getEpochSecond();
    }

    private static BigDecimal fillPrice(JsonNode row) {
        return number(row,row.hasNonNull("avg_fill_price")?"avg_fill_price":"filled_price");
    }

    @Override ExternalFill externalFill(Ticket t,Detail entry,Snapshot bracket,long submitted,long now) {
        var response=client.orderHistory(account,100,null);
        if(!response.success() || response.body()==null) throw new IllegalStateException("Order history unavailable");
        var root=response.body();
        var data=root.has("data")?root.path("data"):root;
        var rows=data.has("orders")?data.path("orders"):data;
        if(!rows.isArray() || rows.size()>=100 || root.path("has_next").asBoolean() || root.path("has_more").asBoolean()
                || data.path("has_next").asBoolean() || data.path("has_more").asBoolean())
            throw new IllegalStateException("Incomplete order history");
        var contract=OptionContract.parse(t.plan().symbol());
        JsonNode buy=null,sell=null;
        for(var row:rows) {
            String symbol=row.path("symbol").asText("").replace(" ","");
            if(!symbol.equals(contract.underlying()) && !symbol.equals(t.plan().symbol())) continue;
            if(!"OPTION".equals(row.path("instrument_type").asText())
                    || !"FILLED".equals(row.path("status").asText(row.path("order_status").asText()))) continue;
            if(filledTime(row)<submitted) continue;
            if(row.hasNonNull("account_id") && !account.equals(row.path("account_id").asText()))
                throw new IllegalStateException("Wrong account");
            if(!symbol.equals(t.plan().symbol()) || row.has("legs")) {
                var leg=singleOption(row,contract,"strike_price");
                if(!row.path("side").asText().equals(leg.path("side").asText()) || !qty(leg,"quantity","total_quantity",t.contracts()))
                    throw new IllegalStateException("Ambiguous option leg");
            }
            String id=row.path("order_id").asText("");
            String clientId=row.path("client_order_id").asText("");
            if(id.isBlank() || !qty(row,"quantity","total_quantity",t.contracts()) || !qty(row,"filled_quantity","filled_qty",t.contracts())
                    || fillPrice(row)==null || fillPrice(row).signum()<=0 || filledTime(row)>now)
                throw new IllegalStateException("Incomplete fill");
            if(buy==null && "BUY_TO_OPEN".equals(row.path("position_intent").asText("BUY_TO_OPEN")) && entry.id().equals(id) && t.entry().equals(clientId)
                    && "BUY".equals(row.path("side").asText()) && entry.average().compareTo(fillPrice(row))==0) buy=row;
            else if(sell==null && "SELL".equals(row.path("side").asText())
                    && "SELL_TO_CLOSE".equals(row.path("position_intent").asText("SELL_TO_CLOSE"))
                    && "NORMAL".equals(row.path("combo_type").asText("NORMAL"))
                    && !id.equals(entry.id()) && !id.equals(bracket.target().id()) && !id.equals(bracket.stop().id())
                    && !List.of(t.entry(),t.target(),t.stop()).contains(clientId)
                    && !t.group().equals(row.path("client_combo_order_id").asText())) sell=row;
            else throw new IllegalStateException("Conflicting executions");
        }
        if(buy==null || sell==null || filledTime(sell)<filledTime(buy))
            throw new IllegalStateException("Unverified external closure");
        return new ExternalFill(entry.id(),sell.path("order_id").asText(),sell.path("execution_id").asText(""),
                filledTime(buy),filledTime(sell),fillPrice(sell));
    }

    /** Require a unique, signed, exact OCC match before sending a closing order. */
    int held(Ticket ticket) {
        var response=client.positions(account,100,null);
        if (!response.success() || response.body()==null) throw new IllegalStateException("Missing positions");
        var root=response.body();
        var rows=root.has("holdings") ? root.path("holdings") : root;
        if (!rows.isArray() || rows.size()>=100 || root.path("has_next").asBoolean() || root.path("has_more").asBoolean())
            throw new IllegalStateException("Incomplete positions");
        int held=0;
        String occ=ticket.plan().symbol();
        String underlying=OptionContract.parse(occ).underlying();
        for (var row:rows) {
            String symbol=row.path("symbol").asText("").replace(" ","");
            if (symbol.isBlank()) throw new IllegalStateException("Ambiguous holding");
            if (symbol.equals(underlying)) {
                if (!"OPTION".equals(row.path("instrument_type").asText()))
                    throw new IllegalStateException("Ambiguous holding");
                var other=known.get();
                if (other.size()>1 && !occ.equals(rowContract(row,underlying,"option_exercise_price"))) {
                    if (other.contains(rowContract(row,underlying,"option_exercise_price"))) continue;
                    throw new IllegalStateException("Option contract mismatch");
                }
                var leg=singleOption(row,OptionContract.parse(occ),"option_exercise_price");
                if (!"OPTION".equals(leg.path("instrument_type").asText()))
                    throw new IllegalStateException("Unexpected holding type");
            } else if (!occ.equals(symbol)) continue;
            if (held!=0 || !row.hasNonNull("quantity") || number(row,"quantity").compareTo(ticket.quantity())!=0
                    || !"LONG".equals(row.path("position_side").asText(row.path("side").asText("LONG"))))
                throw new IllegalStateException("Unexpected position");
            held=ticket.contracts();
        }
        return held;
    }

    Snapshot tighten(Ticket t, BigDecimal next, String expectedTargetId) {
        Snapshot before = snapshot(t);
        check(t,before);
        if (!before.target().id().equals(expectedTargetId))
            throw new IllegalStateException("Profit target changed before stop update");
        if (next.compareTo(before.stop().price()) <= 0 || next.compareTo(t.plan().target()) >= 0)
            throw new IllegalArgumentException("Stop must rise and stay below target");
        String leg=before.stop().legId();
        if (leg==null || leg.isBlank()) throw new IllegalStateException("Missing broker option stop leg ID");
        write("replace", Map.of("modify_orders", List.of(Map.of("client_order_id",t.stop(),
                "stop_price",next.toPlainString(),"quantity",Integer.toString(t.contracts()),
                "legs",List.of(Map.of("id",leg,"quantity",Integer.toString(t.contracts())))))));
        // A successful acknowledgement may precede propagation. Re-read only.
        // WebullV3Client paces each GET. Leave pendingStop intact on any uncertainty.
        for (int attempt=0;attempt<3;attempt++) {
            Snapshot after=snapshot(t);
            check(t,after);
            if (!expectedTargetId.equals(after.target().id()) || !before.stop().id().equals(after.stop().id()))
                throw new IllegalStateException("Unexpected bracket identity after replacement");
            if (next.compareTo(after.stop().price())==0) {
                LOG.info("Verified stop update for {} from {} to {}. Same working target at {} before and after",
                        t.plan().symbol(),before.stop().price(),after.stop().price(),after.target().price());
                return after;
            }
            if (before.stop().price().compareTo(after.stop().price())!=0) break;
        }
        throw new IllegalStateException("Replacement unconfirmed; inspect both exits at broker");
    }
}
