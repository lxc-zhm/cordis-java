package dev.cordis.example.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 不可变的业务数据。金额一律用整数人民币分,不做浮点记账。
 */
public final class Commerce {
    private Commerce() {
    }

    /** 会员等级(定价策略的输入)。 */
    public enum Tier {STANDARD, GOLD}

    /** 订单状态机:待支付 → 已支付/支付失败;已取消。 */
    public enum OrderStatus {PENDING_PAYMENT, PAID, PAYMENT_FAILED, CANCELLED}

    /** 支付回执状态:已扣款/已退款。 */
    public enum PaymentStatus {CAPTURED, REFUNDED}

    /**
     * 商品。
     *
     * @param sku            库存单位编码(唯一键)
     * @param name           展示名
     * @param unitPriceCents 单价(分)
     * @param stock          当前库存
     */
    public record Product(String sku, String name, long unitPriceCents, int stock) {
        public Product {
            requireText(sku, "sku");
            requireText(name, "product name");
            if (unitPriceCents <= 0 || stock < 0) throw new IllegalArgumentException("Invalid price or stock");
        }

        public Product withStock(int value) {
            return new Product(sku, name, unitPriceCents, value);
        }
    }

    /**
     * 购物车条目。
     *
     * @param sku      库存单位编码
     * @param quantity 数量(1–1000)
     */
    public record CartItem(String sku, int quantity) {
        public CartItem {
            requireText(sku, "sku");
            if (quantity < 1 || quantity > 1000)
                throw new IllegalArgumentException("Quantity must be between 1 and 1000");
        }
    }

    /**
     * 结算请求。
     *
     * @param requestKey      幂等键:同一键重复提交返回同一订单
     * @param customerId      顾客 id
     * @param tier            会员等级(参与定价)
     * @param items           购物车
     * @param paymentMethod   沙箱支付方式("declined" 会被拒付)
     * @param shippingAddress 收货地址
     */
    public record Checkout(String requestKey, String customerId, Tier tier, List<CartItem> items,
                           String paymentMethod, String shippingAddress) {
        public Checkout {
            requireText(requestKey, "request key");
            requireText(customerId, "customer id");
            requireText(paymentMethod, "sandbox payment method");
            requireText(shippingAddress, "shipping address");
            Objects.requireNonNull(tier);
            items = List.copyOf(items);
            if (items.isEmpty()) throw new IllegalArgumentException("Cart is empty");
        }
    }

    /**
     * 订单行:下单时的商品与价格快照。
     *
     * @param sku            库存单位编码
     * @param name           商品名快照
     * @param quantity       数量
     * @param unitPriceCents 单价快照(分)
     */
    public record OrderLine(String sku, String name, int quantity, long unitPriceCents) {
        public long subtotalCents() {
            return Math.multiplyExact(unitPriceCents, quantity);
        }
    }

    /**
     * 报价:小计与优惠(分);优惠不得超过小计。
     *
     * @param subtotalCents 小计(分)
     * @param discountCents 优惠(分)
     */
    public record Price(long subtotalCents, long discountCents) {
        public Price {
            if (discountCents < 0 || discountCents > subtotalCents)
                throw new IllegalArgumentException("Invalid quote");
        }

        public long payableCents() {
            return subtotalCents - discountCents;
        }
    }

    /**
     * 订单聚合:请求、行项与状态的历史记录。
     *
     * @param id          订单号
     * @param request     原始结算请求
     * @param lines       订单行(下单快照)
     * @param price       下单时报价(此后不变)
     * @param status      当前状态
     * @param paymentId   成功支付的回执 id(未支付为 null)
     * @param failureCode 失败码(未失败为 null)
     * @param createdAt   创建时间
     */
    public record Order(String id, Checkout request, List<OrderLine> lines, Price price, OrderStatus status,
                        String paymentId, String failureCode, Instant createdAt) {
        public Order {
            lines = List.copyOf(lines);
        }

        public Order paid(String payment) {
            return new Order(id, request, lines, price, OrderStatus.PAID, payment, null, createdAt);
        }

        public Order finish(OrderStatus next, String reason) {
            return new Order(id, request, lines, price, next, paymentId, reason, createdAt);
        }
    }

    /**
     * 支付回执(持久化,保证幂等)。
     *
     * @param id          回执 id
     * @param orderId     关联订单
     * @param amountCents 实扣金额(分)
     * @param status      状态
     */
    public record Payment(String id, String orderId, long amountCents, PaymentStatus status) {
        public Payment refunded() {
            return new Payment(id, orderId, amountCents, PaymentStatus.REFUNDED);
        }
    }

    /**
     * 出库单。
     *
     * @param id              出库单号
     * @param orderId         关联订单
     * @param shippingAddress 收货地址
     * @param createdAt       创建时间
     */
    public record Shipment(String id, String orderId, String shippingAddress, Instant createdAt) {
    }

    /** {@code order/paid} 事件负载。 */
    public record OrderPaid(String tenantId, String orderId) {
    }

    public static final class BusinessException extends RuntimeException {
        /** 稳定业务错误码(如 READ_ONLY / PAYMENT_DECLINED)。 */
        private final String code;

        public BusinessException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    public static void requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
    }
}
