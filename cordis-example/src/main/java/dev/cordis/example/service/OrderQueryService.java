package dev.cordis.example.service;

import dev.cordis.core.coeffect.Service;
import dev.cordis.core.runtime.Context;
import dev.cordis.example.domain.Commerce.Order;
import dev.cordis.example.persistence.CommerceDatabase;
import java.util.List;

/** 只读模型只依赖持久层:支付停机维护时订单历史仍然可查。 */
public final class OrderQueryService extends Service {
    /** 持久层:只读访问,不参与任何写事务。 */
    private final CommerceDatabase database;
    public OrderQueryService(Context ctx, CommerceDatabase database) { super(ctx, "orderQueries"); this.database = database; }
    public Order find(String id) { return database.read(view -> view.order(id)); }
    public List<Order> list() { return database.read(CommerceDatabase.View::orders); }
}
