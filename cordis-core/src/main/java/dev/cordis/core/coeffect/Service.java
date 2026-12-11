package dev.cordis.core.coeffect;

import dev.cordis.core.runtime.Context;

import java.lang.reflect.*;
import java.util.function.BiFunction;

/**
 * 服务持有共享状态。Java 里不做隐式代理:调用方视图是显式的({@link ContextualService})。
 */
public abstract class Service {
    /** 注册时所在(提供者)的上下文。 */
    protected final Context ctx;
    /** 服务名(与 provide 的名字一致)。 */
    public final String name;

    protected Service(Context ctx, String name) {
        this(ctx, name, true);
    }

    /**
     * 传 {@code register=false} 可创建一个视图,背后复用已注册的服务,不重复注册。
     */
    protected Service(Context ctx, String name, boolean register) {
        this.ctx = ctx;
        this.name = name;
        if (register) ctx.provide(name, this, value -> ((Service) value).isAvailable());
    }

    protected boolean isAvailable() {
        return true;
    }

    public Object interceptConfig() {
        return ctx.resolveIntercept(name);
    }

    /**
     * 把一个接口直接注册成上下文服务,无需手写视图类。
     */
    public static <T> ContextualService<T> bind(Class<T> api, BiFunction<Context, MethodCall, Object> invoke) {
        if (!api.isInterface()) throw new IllegalArgumentException("Service API must be an interface");
        return context -> api.cast(Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, (self, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                default -> "ServiceView<" + api.getName() + ">";
            };
            return invoke.apply(context, new MethodCall(method, args == null ? new Object[0] : args));
        }));
    }

    public record MethodCall(Method method, Object[] arguments) {
    }
}
