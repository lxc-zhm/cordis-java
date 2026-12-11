package dev.cordis.core.runtime;

import dev.cordis.core.*;
import dev.cordis.core.coeffect.*;
import dev.cordis.core.effect.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * 一个组件实例。所有生命周期变更都由根上下文串行化。
 */
public final class Fiber {
    static final String INACTIVE = "__INACTIVE__";
    /** 实例编号:撤销(retire)时置 null,作为"已失效"守卫;根 fiber 固定为 0。 */
    public volatile Long uid;
    /** 构造时所在的父上下文。 */
    public final Context parentCtx;
    /** 本实例专属的子上下文(根 fiber 则直接用根上下文)。 */
    public final Context ctx;
    /** 依赖声明:服务名 → 拦截元数据(来自 {@link Plugin#injections()})。 */
    public final Map<String, Object> inject;
    /** 所属的插件运行时(注册表分组);根 fiber 为 null。 */
    public final PluginRuntime runtime;
    /** 插件定义。 */
    public final Plugin plugin;
    /** 已提交生效的依赖视图:服务名 → 绑定;卸载期间置 null,撤销期间仍可读取旧依赖。 */
    public volatile Map<String, Impl> store;
    /** 当前生效配置(经过事件与校验器处理)。 */
    public volatile Object config;
    /** 原始配置(未经校验)。 */
    public volatile Object rawConfig;
    /** 生命周期六态。 */
    public volatile FiberState state = FiberState.PENDING;
    /** 期望的组合标识(revision + 各依赖的绑定 uid);依赖不全时为 INACTIVE。 */
    public volatile String target = INACTIVE;
    /** 已生效的组合标识:与 target 相等即稳定;启动失败或卸载后回到 INACTIVE。 */
    private String epoch = INACTIVE;
    /** 生命周期修订号:restart/update 时递增,强制组合标识变化以触发重载。 */
    private long revision;
    /** 是否有生命周期转换(装载/卸载)正在进行;drive() 的重入守卫。 */
    private boolean running;
    /** 是否处于已装载路径:决定 drive() 先卸载还是先装载。 */
    private boolean loaded;
    /** 最近一次启动/建立失败的原因;非 null 即 FAILED,由 restart/update 清除。 */
    private Throwable error;
    /** 当前转换稳定完成的 Future:await() 等的就是它。 */
    private CompletableFuture<Void> stable = Stages.done();
    /** 撤销本实例(retire)的完成阶段;保证幂等。 */
    private CompletionStage<Void> retirement;
    /** 最近一次 update 的完成阶段:awaitAsync 会顺带等待它。 */
    private CompletableFuture<Void> updateBarrier = Stages.done();
    /** 在父 fiber 上登记的挂载效应:把本实例加入运行时,并在父撤销时触发本实例 retire。 */
    private Disposable retireHandle;
    /** 依赖检查的暂存结果:服务名 → 候选绑定;全部命中才算依赖齐。 */
    private final Map<String, Impl> pendingStore = new LinkedHashMap<>();
    /** 本实例的全部效应记录(含 apply 返回体)。 */
    private final List<EffectRecord> records = new ArrayList<>();
    /** 效应元数据的嵌套栈:登记期间构建诊断树。 */
    private final Deque<EffectMeta> metaStack = new ArrayDeque<>();
    /** 本实例提供的绑定:卸载前先等消费者排空。 */
    private final Set<Impl> provisions = new LinkedHashSet<>();
    /** 本实例保留的他人绑定:卸载时先 release 并等待排空。 */
    private final Set<Impl> retained = new LinkedHashSet<>();
    /** 框架附件(loader 等挂在这里),卸载时清空。 */
    private final Map<String, Object> attachments = new HashMap<>();

    public Object attachment(String key) {
        return root().atomic(() -> attachments.get(key));
    }

    public void attach(String key, Object value) {
        root().atomic(() -> {
            attachments.put(key, value);
            return null;
        });
    }

    /**
     * 提交一次由组件内部/update 钩子就地处理的更新。
     */
    public void commitConfig(Object value) {
        root().atomic(() -> {
            assertActive();
            rawConfig = config = value;
            ctx.events().emit(ctx, "internal/config-updated", this, value);
            return null;
        });
    }

    Fiber(Context parent, Object raw, Plugin plugin, PluginRuntime runtime) {
        this.parentCtx = parent;
        this.rawConfig = raw;
        this.plugin = plugin;
        this.runtime = runtime;
        inject = runtime == null ? Map.of() : new LinkedHashMap<>(plugin.injections());
        if (runtime == null) {
            uid = 0L;
            ctx = parent;
            state = FiberState.ACTIVE;
            store = new LinkedHashMap<>();
            epoch = target = "";
            loaded = true;
            return;
        }
        uid = (long) parent.registry().nextUid();
        ctx = parent.deriveChild(this);
        inject.forEach((name, value) -> {
            if (value != null) ctx.interceptSelf(name, value);
        });
        retireHandle = parent.fiber().effect(c -> {
            runtime.fibers.add(this);
            return (AsyncDisposable) this::retire;
        }, "ctx.plugin()");
        ctx.events().emit(null, "internal/plugin", this);
        if (uid != null && parent.fiber().state != FiberState.UNLOADING) {
            inject.keySet().forEach(this::checkImpl);
            refresh();
        }
    }

    private Context root() {
        return ctx.getRoot();
    }

    public String name() {
        Fiber f = this;
        while (f.runtime != null) {
            if (f.runtime.name != null && !f.runtime.name.isEmpty()) return f.runtime.name;
            f = f.parentCtx.fiber();
        }
        return "root";
    }

    public void assertActive() {
        if (uid == null) throw new CordisException(CordisException.Code.INACTIVE_EFFECT);
    }

    /**
     * 在任何用户代码运行前就已登记、对所有者立即可见(保证重入卸载不漏资源)。
     */
    private final class EffectRecord implements AsyncDisposable {
        /** 拥有本效应的 fiber(实例迁移后不再跟随旧所有者)。 */
        Fiber owner = Fiber.this;
        /** 诊断元数据:效应名 + 嵌套子效应。 */
        final EffectMeta meta;
        /** 累积的逆操作,卸载时按 LIFO 执行。 */
        final List<Disposable> inverses = new ArrayList<>();
        /** 建立完成屏障:回调及异步产物全部就绪(或失败)后完成。 */
        final CompletableFuture<Void> setup = new CompletableFuture<>();
        /** 有效性守卫:dispose 后置 false,惰性迭代不再推进。 */
        boolean armed = true;
        /** 撤销完成阶段:disposeAsync 的幂等凭据。 */
        CompletableFuture<Void> cleanup;

        EffectRecord(String label) {
            meta = new EffectMeta(label);
        }

        @Override
        public CompletionStage<Void> disposeAsync() {
            return root().atomic(() -> {
                if (cleanup != null) return cleanup;
                armed = false;
                cleanup = new CompletableFuture<>();
                setup.handle((v, e) -> null).thenCompose(v -> root().atomic(() -> unwind(inverses)))
                        .whenComplete((v, e) -> root().atomic(() -> {
                            owner.records.remove(this);
                            if (e == null) cleanup.complete(null);
                            else cleanup.completeExceptionally(Stages.cause(e));
                            return null;
                        }));
                return cleanup;
            });
        }

        @Override
        public void dispose() {
            boolean nested = root().inRuntime();
            CompletionStage<Void> task = disposeAsync();
            if (!nested) Stages.join(task);
        }
    }

    public Disposable effect(EffectCallback callback, String label) {
        return root().atomic(() -> {
            assertActive();
            if (state == FiberState.UNLOADING) {
                throw new CordisException(CordisException.Code.INACTIVE_EFFECT);
            }
            EffectRecord record = new EffectRecord(label);
            records.add(record);
            if (!metaStack.isEmpty()) {
                metaStack.peek().children.add(record.meta);
            }
            metaStack.push(record.meta);
            try {
                CompletionStage<Void> task = collect(callback.execute(ctx), record.inverses, () -> record.armed);
                task.whenComplete((v, e) -> root().atomic(() -> {
                    if (e == null) {
                        record.setup.complete(null);
                    } else {
                        record.setup.completeExceptionally(Stages.cause(e));
                        record.disposeAsync();
                    }
                    return null;
                }));
                if (record.setup.isCompletedExceptionally()) {
                    Stages.join(record.setup);
                }
            } catch (Throwable e) {
                record.setup.completeExceptionally(e);
                record.disposeAsync();
                throw Stages.propagate(e);
            } finally {
                metaStack.pop();
            }
            return record;
        });
    }

    private CompletionStage<Void> collect(Object value, List<Disposable> sink, BooleanSupplier guard) {
        if (value == null) {
            return Stages.done();
        }
        if (value instanceof Disposable disposable) {
            sink.add(disposable);
            return Stages.done();
        }
        if (value instanceof CompletionStage<?> stage)
            return stage.thenCompose(result -> root().atomic(() -> collect(result, sink, guard)));
        if (value instanceof AsyncEffect iterator) {
            return collectAsync(iterator, sink, guard);
        }
        if (value instanceof Iterable<?> iterable) {
            Iterator<?> iterator = iterable.iterator();
            // 先检查 guard 再推进惰性迭代器;已完成的步骤,其逆操作必须保留。
            while (guard.getAsBoolean() && iterator.hasNext()) {
                Object next = iterator.next();
                if (next == null) continue;
                if (!(next instanceof Disposable disposable))
                    throw new IllegalArgumentException("Invalid effect stage: " + next);
                sink.add(disposable);
            }
            return Stages.done();
        }
        throw new IllegalArgumentException("Invalid effect: " + value.getClass());
    }

    private CompletionStage<Void> collectAsync(AsyncEffect iterator, List<Disposable> sink, BooleanSupplier guard) {
        // 蹦床(trampoline)已完成的步骤,避免长同步生产者打爆调用栈。
        while (guard.getAsBoolean()) {
            CompletionStage<AsyncEffect.Step> next = iterator.next();
            CompletableFuture<AsyncEffect.Step> future = next.toCompletableFuture();
            if (!future.isDone()) return next.thenCompose(step -> root().atomic(() -> {
                if (step != null && step.inverse() != null) sink.add(step.inverse());
                return step == null || step.done() ? Stages.done() : collectAsync(iterator, sink, guard);
            }));
            AsyncEffect.Step step = future.join();
            if (step != null && step.inverse() != null) sink.add(step.inverse());
            if (step == null || step.done()) return Stages.done();
        }
        return Stages.done();
    }

    private CompletionStage<Void> unwind(List<? extends Disposable> inverses) {
        List<Disposable> copy = new ArrayList<>(inverses);
        inverses.clear();
        CompletionStage<Void> task = Stages.done();
        List<Throwable> errors = new ArrayList<>();
        for (int i = copy.size() - 1; i >= 0; i--) {
            Disposable disposable = copy.get(i);
            task = task.thenCompose(v -> root().atomic(() -> Stages.dispose(disposable)))
                    .handle((v, e) -> {
                        if (e != null) errors.add(Stages.cause(e));
                        return null;
                    });
        }
        return task.thenCompose(v -> {
            if (errors.isEmpty()) return Stages.done();
            Throwable first = errors.getFirst();
            errors.stream().skip(1).filter(e -> e != first).forEach(first::addSuppressed);
            return CompletableFuture.failedFuture(first);
        });
    }

    public List<EffectMeta> getEffects() {
        return root().atomic(() -> records.stream().map(record -> record.meta).toList());
    }

    public void checkImpl(String name) {
        root().atomic(() -> {
            Impl impl = ctx.reflect().getImpl(ctx, name, true);
            try {
                Object candidate = impl == null ? null : impl.value instanceof ContextualService<?> service ? service.inContext(ctx) : impl.value;
                if (impl == null || (impl.check != null && !impl.check.test(candidate))) pendingStore.remove(name);
                else pendingStore.put(name, impl);
            } catch (Throwable e) {
                ctx.logger("cordis").error(e);
                pendingStore.remove(name);
            }
            return null;
        });
    }

    public void refresh() {
        root().atomic(() -> {
            StringBuilder digest = new StringBuilder().append(revision);
            for (String name : inject.keySet()) {
                Impl impl = pendingStore.get(name);
                if (impl == null) {
                    digest = null;
                    break;
                }
                digest.append(':').append(impl.uid);
            }
            target = uid == null || digest == null ? INACTIVE : digest.toString();
            if (error == null && !Objects.equals(epoch, target)) {
                epoch = target;
                drive();
            }
            return null;
        });
    }

    private void drive() {
        if (running) return;
        if (!loaded && (INACTIVE.equals(epoch) || uid == null) && records.isEmpty()) {
            setState(resting());
            return;
        }
        running = true;
        stable = new CompletableFuture<>();
        if (loaded || !records.isEmpty()) unload();
        else load();
    }

    private void load() {
        if (uid == null || INACTIVE.equals(epoch)) {
            finish();
            return;
        }
        loaded = true;
        if (runtime == null) {
            store = new LinkedHashMap<>();
            finish();
            return;
        }
        String startEpoch = epoch;
        store = new LinkedHashMap<>(pendingStore);
        for (Impl impl : store.values())
            if (impl.fiber != this) {
                impl.retain(this);
                retained.add(impl);
            }
        setState(FiberState.LOADING);
        // apply 的返回值与 ctx.effect 走同一条对所有者可见的登记路径。
        EffectRecord body = new EffectRecord(name() + ".apply");
        records.add(body);
        metaStack.push(body.meta);
        CompletionStage<Void> execution;
        try {
            config = resolveConfig(rawConfig);
            execution = collect(plugin.apply(ctx, config), body.inverses, () -> uid != null && Objects.equals(epoch, startEpoch));
        } catch (Throwable e) {
            execution = CompletableFuture.failedFuture(e);
        } finally {
            metaStack.pop();
        }
        execution.whenComplete((v, failure) -> root().atomic(() -> {
            if (records.remove(body)) records.add(body);
            if (failure == null) body.setup.complete(null);
            else body.setup.completeExceptionally(Stages.cause(failure));
            // apply 返回后,显式效应可能仍在建立中。
            CompletableFuture<?>[] setups = records.stream().map(record -> record.setup).toArray(CompletableFuture[]::new);
            CompletableFuture.allOf(setups).whenComplete((ignored, setupError) -> root().atomic(() -> {
                if (setupError != null && Objects.equals(epoch, startEpoch) && uid != null) {
                    error = Stages.cause(setupError);
                    epoch = INACTIVE;
                    ctx.logger(name()).error(error);
                }
                if (uid != null && Objects.equals(epoch, startEpoch)) {
                    finish();
                } else unload();
                return null;
            }));
            return null;
        }));
    }

    private void unload() {
        setState(FiberState.UNLOADING); // publish departure before waiting or invoking any inverse
        CompletableFuture<?>[] dependents = provisions.stream().map(Impl::drained)
                .map(CompletionStage::toCompletableFuture).toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(dependents).thenCompose(v -> root().atomic(() -> unwind(records)))
                .whenComplete((v, failure) -> root().atomic(() -> {
                    if (failure != null) ctx.logger(name()).error(Stages.cause(failure));
                    retained.forEach(impl -> impl.release(this));
                    retained.clear();
                    store = null;
                    loaded = false;
                    attachments.clear();
                    if (uid != null && !INACTIVE.equals(epoch) && error == null) load();
                    else finish();
                    return null;
                }));
    }

    private FiberState resting() {
        if (uid == null) return FiberState.DISPOSED;
        if (error != null) return FiberState.FAILED;
        return loaded ? FiberState.ACTIVE : FiberState.PENDING;
    }

    private void finish() {
        CompletableFuture<Void> completed = stable;
        running = false;
        setState(resting());
        completed.complete(null);
    }

    private void setState(FiberState next) {
        FiberState old = state;
        state = next;
        if (old == next) return;
        ctx.events().emit(null, "internal/status", this, old);
        if ((old == FiberState.ACTIVE) != (next == FiberState.ACTIVE)) {
            for (Impl impl : List.copyOf(provisions)) ctx.reflect().notify(impl.context, List.of(impl.name));
        }
    }

    Object resolveConfig(Object raw) {
        Object value = ctx.events().waterfall(ctx, "internal/config", raw, (Supplier<Object>) () -> raw);
        if (plugin != null && plugin.schema() != null) return plugin.schema().validate(value);
        return value;
    }

    public Object getRawConfig() {
        return rawConfig;
    }

    public Object getEffectiveConfig() {
        return config;
    }

    public CompletionStage<Fiber> awaitAsync() {
        return root().atomic(() -> {
            CompletableFuture<Void> observedUpdate = updateBarrier;
            return CompletableFuture.allOf(stable, observedUpdate).thenCompose(v -> root().atomic(() -> {
                if (running || observedUpdate != updateBarrier) return awaitAsync();
                return error == null ? CompletableFuture.completedFuture(this) : CompletableFuture.failedFuture(error);
            }));
        });
    }

    public Fiber await() {
        if (root().inRuntime() && running)
            throw new IllegalStateException("Use awaitAsync inside a lifecycle callback");
        Stages.join(awaitAsync());
        return this;
    }

    public Fiber restart() {
        root().atomic(() -> {
            assertActive();
            error = null;
            revision++;
            refresh();
            return null;
        });
        if (!root().inRuntime()) await();
        return this;
    }

    public void update(Object newConfig) {
        root().atomic(() -> {
            assertActive();
            rawConfig = newConfig;
            Object candidate = state == FiberState.ACTIVE ? resolveConfig(newConfig) : newConfig;
            Object updateResult = ctx.events().waterfall(ctx, "internal/update", candidate, Boolean.FALSE, (Supplier<Object>) () -> {
                rawConfig = newConfig;
                config = candidate;
                error = null;
                revision++;
                refresh();
                ctx.events().emit(ctx, "internal/config-updated", this, newConfig);
                return null;
            });
            updateBarrier = updateResult instanceof CompletionStage<?> task ? task.thenApply(v -> (Void) null).toCompletableFuture() : Stages.done();
            return null;
        });
        if (!root().inRuntime()) await();
    }

    public CompletionStage<Fiber> updateAsync(Object value) {
        try {
            return root().atomic(() -> {
                update(value);
                return awaitAsync();
            });
        } catch (Throwable error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    public CompletionStage<Fiber> restartAsync() {
        try {
            return root().atomic(() -> {
                restart();
                return awaitAsync();
            });
        } catch (Throwable error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    private CompletionStage<Void> retire() {
        return root().atomic(() -> {
            if (retirement != null) return retirement;
            CompletableFuture<Void> result = new CompletableFuture<>();
            retirement = result;
            uid = null;
            target = epoch = INACTIVE;
            ctx.events().emit(null, "internal/plugin", this);
            drive();
            stable.whenComplete((v, e) -> root().atomic(() -> {
                if (runtime != null) {
                    runtime.fibers.remove(this);
                    if (runtime.fibers.isEmpty()) ctx.registry().removeRuntime(runtime);
                }
                result.complete(null);
                return null;
            }));
            return result;
        });
    }

    /**
     * 托管条目迁移时转移结构性逆操作的所有权,不执行撤销。
     */
    public void transferOwnership(Fiber nextOwner) {
        root().atomic(() -> {
            assertActive();
            nextOwner.assertActive();
            if (nextOwner.root() != root()) throw new IllegalArgumentException("Different application roots");
            if (!(retireHandle instanceof Fiber.EffectRecord record))
                throw new IllegalStateException("Root has no structural owner");
            if (record.owner != nextOwner) {
                record.owner.records.remove(record);
                nextOwner.records.add(record);
                record.owner = nextOwner;
            }
            return null;
        });
    }

    public CompletionStage<Void> disposeAsync() {
        if (retireHandle instanceof AsyncDisposable async) return async.disposeAsync();
        return retire();
    }

    public void dispose() {
        boolean nested = root().inRuntime();
        CompletionStage<Void> task = disposeAsync();
        if (!nested) Stages.join(task);
    }

    public Set<Impl> provisions() {
        return root().atomic(() -> Set.copyOf(provisions));
    }

    Disposable provide(Context from, String name, Object value, Predicate<Object> check) {
        return effect(c -> {
            ReflectService reflect = ctx.reflect();
            RealmKey key = from.resolveRealm(name);
            if (reflect.bindingAt(key) != null || reflect.accessor(name) != null) {
                throw new CordisException(CordisException.Code.DUPLICATE_PROVIDE, "duplicate service: " + name);
            }
            Impl impl = new Impl(name, this, from, key, value, check);
            provisions.add(impl);
            reflect.bind(key, impl);
            if (store != null) {
                store.put(name, impl);
            }
            if (state == FiberState.ACTIVE) {
                reflect.notify(from, List.of(name));
            }
            return (AsyncDisposable) () -> root().atomic(() -> {
                impl.withdrawn = true;
                reflect.notify(from, List.of(name));
                return impl.drained().thenRun(() -> root().atomic(() -> {
                    if (reflect.bindingAt(impl.realm) == impl) reflect.unbind(impl.realm);
                    provisions.remove(impl);
                    if (store != null && store.get(name) == impl) store.remove(name);
                    reflect.notify(from, List.of(name));
                    return null;
                }));
            });
        }, "ctx.provide(\"" + name + "\")");
    }

    @Override
    public String toString() {
        return "Fiber<" + name() + "#" + uid + ":" + state + ">";
    }
}
