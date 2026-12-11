package dev.cordis.example.plugins;

import dev.cordis.core.runtime.Context;
import dev.cordis.example.domain.Commerce.*;
import dev.cordis.example.service.PricingPolicy;
import java.math.*;

/** 新上线的促销:GOLD 会员达到最低消费后享受可配置折扣。 */
public final class MemberPricingPlugin extends StandardPricingPlugin {
    @Override public String name() { return "member-pricing"; }
    @Override public Object apply(Context ctx, Object config) {
        Config promotion = (Config) config;
        ctx.provide("pricing", (PricingPolicy) (tier, lines) -> {
            long subtotal = subtotal(lines);
            long discount = tier == Tier.GOLD && subtotal >= promotion.minimumSubtotalCents()
                    ? BigDecimal.valueOf(subtotal).multiply(BigDecimal.valueOf(promotion.goldDiscountBasisPoints()))
                    .divide(BigDecimal.valueOf(10000), 0, RoundingMode.HALF_UP).longValueExact() : 0;
            return new Price(subtotal, discount);
        }); return null;
    }
}
