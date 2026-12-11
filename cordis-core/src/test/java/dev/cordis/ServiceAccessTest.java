package dev.cordis;

import dev.cordis.core.CordisException;
import dev.cordis.core.runtime.Fiber;
import dev.cordis.core.Plugin;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 服务访问规则:没声明不能看,没加载不能拿。 */
class ServiceAccessTest {

    static Plugin consumer() {
        return new Plugin() {
            @Override
            public String name() {
                return "consumer";
            }

            @Override
            public List<String> inject() {
                return List.of("svc");
            }

            @Override
            public Object apply(dev.cordis.core.runtime.Context ctx, Object config) {
                assertEquals("v", ctx.get("svc"));
                return null;
            }
        };
    }

    @Test
    void undeclaredAccessFromPluginContextThrows() {
        dev.cordis.core.runtime.Context root = dev.cordis.core.runtime.Context.createRoot();
        // 提供者是普通插件 fiber:它的绑定不是全局可用的权威
        root.plugin(new Plugin() {
            @Override
            public String name() {
                return "provider";
            }

            @Override
            public Object apply(dev.cordis.core.runtime.Context ctx, Object config) {
                ctx.provide("svc", "v");
                return null;
            }
        }).await();
        Fiber fiber = root.plugin(new Plugin() {
            @Override
            public Object apply(dev.cordis.core.runtime.Context ctx, Object config) {
                return null;
            }
        }).await();
        // 消费者从未声明 svc:即使服务已提供,访问也被拒绝
        CordisException e = assertThrows(CordisException.class, () -> fiber.ctx.get("svc"));
        assertEquals(CordisException.Code.UNDECLARED_ACCESS, e.getCode());
    }

    @Test
    void declaredAccessOnUnloadedFiberThrowsInactive() {
        dev.cordis.core.runtime.Context root = dev.cordis.core.runtime.Context.createRoot();
        final dev.cordis.core.runtime.Context[] captured = new dev.cordis.core.runtime.Context[1];
        Fiber fiber = root.plugin(new Plugin() {
            @Override
            public List<String> inject() {
                return List.of("svc");
            }

            @Override
            public Object apply(dev.cordis.core.runtime.Context ctx, Object config) {
                captured[0] = ctx;
                return null;
            }
        });
        assertEquals(dev.cordis.core.runtime.FiberState.PENDING, fiber.state);
        // fiber 声明了 svc 但尚未加载:访问以 INACTIVE_ACCESS 失败
        dev.cordis.core.CordisException e = assertThrows(dev.cordis.core.CordisException.class,
                () -> fiber.ctx.get("svc"));
        assertEquals(CordisException.Code.INACTIVE_ACCESS, e.getCode());
        assertNotNull(captured);
    }

    @Test
    void rootAccessIsNonStrict() {
        dev.cordis.core.runtime.Context root = dev.cordis.core.runtime.Context.createRoot();
        root.provide("any", 42);
        assertEquals(42, ((Number) root.get("any")).intValue());
        assertNull(root.get("missing"));
    }

    @Test
    void setRules() {
        dev.cordis.core.runtime.Context root = dev.cordis.core.runtime.Context.createRoot();
        final dev.cordis.core.runtime.Context[] captured = new dev.cordis.core.runtime.Context[1];
        root.plugin(new Plugin() {
            @Override
            public Object apply(dev.cordis.core.runtime.Context ctx, Object config) {
                captured[0] = ctx;
                ctx.provide("state", "initial");
                ctx.set("state", "updated"); // the providing fiber may set
                assertEquals("updated", ctx.get("state"));
                return null;
            }
        }).await();
        // 其他 fiber 不得修改它
        assertThrows(CordisException.class, () -> root.set("state", "x"));
        assertThrows(CordisException.class, () -> root.set("never-provided", "x"));
    }
}
