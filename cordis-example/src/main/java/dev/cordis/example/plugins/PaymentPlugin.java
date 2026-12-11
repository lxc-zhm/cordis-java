package dev.cordis.example.plugins;

import dev.cordis.core.Plugin;
import dev.cordis.core.runtime.Context;
import dev.cordis.example.service.PaymentService;
import java.util.List;

/** 沙箱支付提供者可独立停机维护,不影响已持久化的回执。 */
public final class PaymentPlugin implements Plugin {
    @Override public List<String> inject() { return List.of("database"); }
    @Override public Object apply(Context ctx, Object config) { new PaymentService(ctx, ctx.get("database")); return null; }
}
