package dev.cordis;

import dev.cordis.core.Plugin;
import dev.cordis.hmr.HmrEngine;
import dev.cordis.hmr.ModuleGraph;
import dev.cordis.loader.ComponentLoader;
import dev.cordis.loader.Entry;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 热模块替换:分类、陈旧检测、事务回滚。 */
class HmrTest {

    static ModuleGraph graph(Map<String, Set<String>> imports) {
        return url -> imports.getOrDefault(url, Set.of());
    }

    @Test
    void classifyResolvesEntangledModulesAndDeclinesPlainDependencies() {
        // impl(已暂存,已变更) ← wrapper(循环引用:wrapper imports impl → 一并重载);
        // core 只是变更文件的普通依赖 → declined(重载时被重新 resolve,不会被替换)
        Map<String, Set<String>> imports = new HashMap<>();
        imports.put("impl", Set.of("wrapper", "core"));
        imports.put("wrapper", Set.of("impl"));
        imports.put("core", Set.of());
        ModuleGraph g = graph(imports);

        HmrEngine.Classification c = HmrEngine.classify(Set.of("impl"), Set.of(), g);
        assertTrue(c.accepted().containsAll(Set.of("impl", "wrapper")));
        assertTrue(c.declined().contains("core"));
    }

    @Test
    void classifyAcceptsModulesInCycleWithAcceptedOnesAndDefaultsUndecided() {
        // S(已暂存) → x → y → x:y 永远到不了已接受的模块 → undecided → declined
        Map<String, Set<String>> imports = new HashMap<>();
        imports.put("S", Set.of("x"));
        imports.put("x", Set.of("y"));
        imports.put("y", Set.of("x"));
        ModuleGraph g = graph(imports);

        HmrEngine.Classification c = HmrEngine.classify(Set.of("S"), Set.of(), g);
        assertTrue(c.accepted().contains("S"));
        assertFalse(c.accepted().contains("x"));
        assertTrue(c.declined().containsAll(Set.of("x", "y")));

        // 与已接受模块处于同一循环的模块会被接受(x2 imports S)
        Map<String, Set<String>> imports2 = new HashMap<>();
        imports2.put("S", Set.of("x2"));
        imports2.put("x2", Set.of("S"));
        HmrEngine.Classification c2 = HmrEngine.classify(Set.of("S"), Set.of(), graph(imports2));
        assertTrue(c2.accepted().containsAll(Set.of("S", "x2")));
    }

    @Test
    void externalsAreNeverAccepted() {
        Map<String, Set<String>> imports = new HashMap<>();
        imports.put("app", Set.of("changed"));
        ModuleGraph g = graph(imports);
        HmrEngine.Classification c = HmrEngine.classify(Set.of("changed"), Set.of("app"), g);
        assertFalse(c.accepted().contains("app"));
        assertTrue(c.declined().contains("app"));
    }

    @Test
    void detectStaleFindsEntriesReachingChangedModules() {
        Map<String, Set<String>> imports = new HashMap<>();
        imports.put("entry1", Set.of("changed"));
        imports.put("entry2", Set.of("untouched"));
        ModuleGraph g = graph(imports);

        Set<String> accepted = HmrEngine.classify(Set.of("changed"), Set.of(), g).accepted();
        Set<String> stale = HmrEngine.detectStale(List.of("entry1", "entry2"), accepted, Set.of(), g);
        assertEquals(Set.of("entry1"), stale);
    }

    @Test
    void transactionalReloadRollsBackOnFailure() throws Exception {
        // 模块注册表:greeting v1 在运行;"被编辑的"模块在 resolve 时抛错
        java.util.function.Supplier<Plugin> v1 = () -> Plugin.of("greeting", List.of(), (ctx, cfg) -> {
            ctx.provide("greet-value", "v1");
            return null;
        });
        java.util.function.Supplier<Plugin> v2 = () -> Plugin.of("greeting", List.of(), (ctx, cfg) -> {
            ctx.provide("greet-value", "v2");
            return null;
        });
        java.util.function.Supplier<Plugin> broken = () -> {
            throw new RuntimeException("syntax error");
        };

        Map<String, java.util.function.Supplier<Plugin>> modules = new HashMap<>();
        modules.put("greeting", v1);
        AtomicInteger loads = new AtomicInteger();
        modules.put("consumer", () -> new Plugin() {
            @Override
            public List<String> inject() {
                return List.of("greet-value");
            }

            @Override
            public Object apply(dev.cordis.core.runtime.Context ctx, Object config) {
                loads.incrementAndGet();
                return null;
            }
        });

        dev.cordis.core.runtime.Context root = dev.cordis.core.runtime.Context.createRoot();
        ComponentLoader loader = new ComponentLoader(root, url -> modules.get(url).get());
        loader.load(List.of(
                Entry.of("greeting", "greeting").build(),
                Entry.of("consumer", "consumer").build()));
        assertEquals("v1", root.get("greet-value"));

        // 热替换到 v2:只有 greeting 的 fiber 被替换
        modules.put("greeting", v2);
        Map<String, Plugin> fresh = Map.of("greeting", v2.get());
        HmrEngine.reload(loader, List.of("greeting"), fresh, null);
        assertEquals("v2", root.get("greet-value"));
        // 消费者也跟着重载 —— 它的依赖现在由新 fiber 提供
        // (cordis 以提供者身份识别绑定,而不是以值)
        assertTrue(loads.get() >= 2);

        // 坏模块导致重载失败,并回滚到上一个组件
        modules.put("greeting", broken);
        assertThrows(RuntimeException.class, () ->
                HmrEngine.reload(loader, List.of("greeting"), Map.of(), null));
        assertEquals("v2", root.get("greet-value")); // v2 still serving after rollback
    }
}
