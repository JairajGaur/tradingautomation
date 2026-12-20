package com.trading.broker;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Fresh account-level option data and close-only execution; failures must throw. */
public interface OptionClosingBroker {
    class Rejected extends RuntimeException {
        public Rejected(String message) { super(message); }
    }
    record Contract(String symbol, LocalDate expiry, String type, BigDecimal strike) {
        public String key() { return symbol + ":" + expiry + ":" + type + ":" + strike.stripTrailingZeros(); }
    }
    record Position(Contract contract, int quantity, BigDecimal costPrice, BigDecimal lastPrice) {
        public Position(Contract contract, int quantity) { this(contract, quantity, null, null); }
        /** Premium return, excluding fees. A short position profits when its premium falls. */
        public boolean hitsReturnThreshold(BigDecimal takeProfitPct, BigDecimal stopLossPct) {
            if (costPrice == null || lastPrice == null || costPrice.signum() <= 0 || lastPrice.signum() < 0 || quantity == 0) return false;
            BigDecimal pnl = lastPrice.subtract(costPrice).multiply(BigDecimal.valueOf(quantity > 0 ? 100 : -100));
            return pnl.compareTo(costPrice.multiply(takeProfitPct)) > 0
                    || pnl.compareTo(costPrice.multiply(stopLossPct)) <= 0;
        }
    }
    record Order(String clientId, Contract contract, String status, String type,
                 String side, BigDecimal stopPrice, String comboType, boolean singleLeg, String positionIntent) {
        public Order(String clientId, Contract contract, String status, String type) {
            this(clientId, contract, status, type, null, null, null, false, null);
        }
        public boolean isClosingStop(Position position) {
            String closeSide = position.quantity() > 0 ? "SELL" : "BUY";
            return singleLeg && contract.key().equals(position.contract().key()) && closeSide.equals(side)
                    && (positionIntent == null || positionIntent.isBlank() || (closeSide + "_TO_CLOSE").equals(positionIntent))
                    && java.util.Set.of("STOP_LOSS", "STOP_LOSS_LIMIT", "STOP", "STOP_LIMIT").contains(type)
                    && stopPrice != null && stopPrice.signum() > 0;
        }
        public boolean protectsAtLeast(Position position, BigDecimal target) {
            return position.quantity() > 0 ? stopPrice.compareTo(target) >= 0 : stopPrice.compareTo(target) <= 0;
        }
    }
    String accountId();
    List<Position> positions(String account);
    List<Order> openOrders(String account);
    String orderStatus(String account, String clientId);
    void close(String account, Position position, String clientId);
    void cancel(String account, String clientId);
    /** Amend an existing stop only; preserve TP, quantity and order linkage. */
    void moveStopToBreakeven(String account, Position position, Order order, BigDecimal target);
}
