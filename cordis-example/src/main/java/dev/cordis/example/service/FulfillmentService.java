package dev.cordis.example.service;

import dev.cordis.core.coeffect.Service;
import dev.cordis.core.runtime.Context;
import dev.cordis.example.domain.Commerce.*;
import dev.cordis.example.persistence.CommerceDatabase;
import java.time.Instant;
import java.util.List;

/** 本地仓配持久化适配器。outbox 发送与出库单创建在同一事务内提交。 */
public final class FulfillmentService extends Service {
    /** 持久层:出库单与 outbox 都写在这里。 */
    private final CommerceDatabase database;
    public FulfillmentService(Context ctx, CommerceDatabase database) { super(ctx, "fulfillment"); this.database = database; }
    public int dispatchPending() {
        return database.transaction(tx -> {
            int count = 0;
            for (String id : tx.pendingDeliveries()) {
                Order order = tx.order(id);
                if (order.status() != OrderStatus.PAID) continue;
                if (tx.shipment(id) == null) {
                    tx.shipment(new Shipment("shipment-" + id, id, order.request().shippingAddress(), Instant.now())); count++;
                }
                tx.delivered(id);
            }
            return count;
        });
    }
    public List<Shipment> shipments() { return database.read(CommerceDatabase.View::shipments); }
    public int pendingCount() { return database.read(view -> view.pendingDeliveries().size()); }
}
