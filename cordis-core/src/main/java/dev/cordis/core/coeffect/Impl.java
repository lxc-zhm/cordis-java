package dev.cordis.core.coeffect;

import dev.cordis.core.runtime.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * 一次提供(绑定)拥有独立的身份与作用域,并记录保留它的依赖方,撤销时用于等待排空。
 */
public final class Impl {
    private static final AtomicLong IDS = new AtomicLong();
    /** 全局自增的提供序号:提供者身份的唯一标识,消费者按它感知“重新提供”。 */
    public final long uid = IDS.incrementAndGet();
    /** 服务名。 */
    public final String name;
    /** 提供者的 fiber:绑定随它的生命周期存亡。 */
    public final Fiber fiber;
    /** 提供者所在的上下文(解析隔离域、派发事件用)。 */
    public final Context context;
    /** 这条绑定落在哪个隔离域。 */
    public RealmKey realm;
    /** 提供的值;ctx.set 只会改这里。 */
    public volatile Object value;
    /** 可用性检查:默认可用;服务可按需收紧(如维护期返回 false)。 */
    public final Predicate<Object> check;
    /** 提供者是否已撤回这条绑定。 */
    public boolean withdrawn;
    /** 仍在读取这条绑定的消费者 fiber:排空前不能真正失效。 */
    private final Set<Fiber> dependents = new LinkedHashSet<>();
    /** 所有消费者都释放后完成的 Future(撤销时等待排空)。 */
    private CompletableFuture<Void> drain;

    public Impl(String name, Fiber fiber, Context context, RealmKey realm, Object value, Predicate<Object> check) {
        this.name = name;
        this.fiber = fiber;
        this.context = context;
        this.realm = realm;
        this.value = value;
        this.check = check;
    }

    public void retain(Fiber dependent) {
        dependents.add(dependent);
    }

    public void release(Fiber dependent) {
        dependents.remove(dependent);
        if (dependents.isEmpty() && drain != null) {
            drain.complete(null);
            drain = null;
        }
    }

    public CompletionStage<Void> drained() {
        if (dependents.isEmpty()) return CompletableFuture.completedFuture(null);
        if (drain == null) drain = new CompletableFuture<>();
        return drain;
    }

    @Override
    public String toString() {
        return "Impl(" + name + "#" + uid + ")";
    }
}
