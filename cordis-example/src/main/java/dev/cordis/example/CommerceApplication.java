package dev.cordis.example;

import dev.cordis.core.Plugin;
import dev.cordis.core.runtime.Context;
import dev.cordis.example.plugins.*;
import dev.cordis.example.service.*;
import dev.cordis.hmr.HmrEngine;
import dev.cordis.loader.*;

import java.nio.file.Path;
import java.util.*;

/**
 * 按租户组织的业务组合。公开方法对应管理后台会执行的运维操作。
 */
public final class CommerceApplication implements AutoCloseable {
    public static final List<String> SERVICES = List.of("database", "inventory", "payments", "pricing", "orders", "orderQueries", "fulfillment");
    /** 本租户的隔离上下文:所有业务服务都在这里解析。 */
    public final Context context;
    /** 本租户的配置加载器:启停插件、换促销都通过调和完成。 */
    public final ComponentLoader loader;
    /** 数据库配置(快照文件 + 租户 id),每次调和复用。 */
    private final DatabasePlugin.Config database;
    /** 当前生效的定价插件(标准定价或热替换后的会员促销)。 */
    private Plugin pricing = new StandardPricingPlugin();
    /** 促销参数:满减门槛与折扣。 */
    private StandardPricingPlugin.Config promotion = new StandardPricingPlugin.Config(10000, 1000);
    /** 支付/仓配的启停开关(模拟停机维护)。 */
    private boolean paymentEnabled = true, fulfillmentEnabled = true;

    public CommerceApplication(Context root, String tenantId, Path file) {
        Context scope = root;
        for (String service : SERVICES) {
            scope = scope.isolate(service, tenantId);
        }
        context = scope;
        database = new DatabasePlugin.Config(file, tenantId);
        loader = new ComponentLoader(context, url -> switch (url) {
            case "database" -> new DatabasePlugin();
            case "inventory" -> new InventoryPlugin();
            case "payments" -> new PaymentPlugin();
            case "orders" -> new OrderPlugin();
            case "fulfillment" -> new FulfillmentPlugin();
            case "orderQueries" -> new OrderQueryPlugin();
            case "pricing" -> pricing;
            default -> throw new IllegalArgumentException("Unknown business plugin: " + url);
        });
        try {
            reconcile();
        } catch (RuntimeException | Error failure) {
            loader.close();
            throw failure;
        }
    }

    private void reconcile() {
        // 消费者故意排在提供者前面:激活由服务声明驱动,不受加载顺序约束。
        loader.load(List.of(Entry.of("orders", "orders").build(), Entry.of("orderQueries", "orderQueries").build(),
                Entry.of("fulfillment", "fulfillment").disabled(!fulfillmentEnabled).build(),
                Entry.of("inventory", "inventory").build(), Entry.of("payments", "payments").disabled(!paymentEnabled).build(),
                Entry.of("pricing", "pricing").config(promotion).build(), Entry.of("database", "database").config(database).build()));
        for (String id : loader.ids()) if (loader.mounted(id).fiber != null) loader.mounted(id).fiber.await();
    }

    public OrderService orders() {
        return context.get("orders");
    }

    public OrderQueryService queries() {
        return context.get("orderQueries");
    }

    public InventoryService inventory() {
        return context.get("inventory");
    }

    public PaymentService payments() {
        return context.get("payments");
    }

    public FulfillmentService fulfillment() {
        return context.get("fulfillment");
    }

    public OrderService auditOrders() {
        return context.intercept("orders", Map.of("readOnly", true)).get("orders");
    }

    public void paymentEnabled(boolean value) {
        paymentEnabled = value;
        reconcile();
    }

    public void fulfillmentEnabled(boolean value) {
        fulfillmentEnabled = value;
        reconcile();
    }

    public void promotion(StandardPricingPlugin.Config value) {
        promotion = value;
        reconcile();
    }

    public void replacePricing(Plugin replacement) throws Exception {
        HmrEngine.reload(loader, List.of("pricing"), Map.of("pricing", replacement), null);
        pricing = replacement;
    }

    @Override
    public void close() {
        loader.close();
    }
}
