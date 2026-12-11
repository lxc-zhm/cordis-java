package dev.cordis.loader;

import dev.cordis.core.Plugin;
import dev.cordis.hmr.ModuleGraph;

import javax.tools.*;
import java.net.*;
import java.nio.file.*;
import java.io.*;
import java.util.*;
import java.util.regex.*;

/**
 * 把源码目录用当前 JDK 编译成独立的一代加载器。
 * Cordis 核心 API 类来自宿主 ClassLoader;源码类来自这一代。
 */
public final class JavaModuleResolver implements PluginResolver, ModuleGraph, AutoCloseable {
    /** 源码根目录。 */
    private final Path sourceRoot;
    /** 编译用 classpath(默认取宿主 classpath,可显式传入)。 */
    private final String classpath;
    /** 历代编译产物:保留到 close,支持回滚与延迟类加载。 */
    private final List<Generation> generations = new ArrayList<>();
    /** 当前生效的一代。 */
    private Generation current;
    /** 事务中待提交的新一代(beginReload 编译,commit 生效或放弃丢弃)。 */
    private Generation pending;
    /** 已关闭。 */
    private boolean closed;

    public JavaModuleResolver(Path sourceRoot) throws IOException {
        this(sourceRoot, hostClasspath());
    }

    private static String hostClasspath() {
        Set<String> paths = new LinkedHashSet<>(List.of(System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(File.pathSeparator))));
        try {
            paths.add(Path.of(Plugin.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        } catch (Exception error) {
            throw new IllegalStateException("Cannot locate Cordis API classes", error);
        }
        for (ClassLoader loader = Thread.currentThread().getContextClassLoader(); loader != null; loader = loader.getParent())
            if (loader instanceof URLClassLoader urls) for (URL url : urls.getURLs())
                if (url.getProtocol().equals("file"))
                    try {
                        paths.add(Path.of(url.toURI()).toString());
                    } catch (URISyntaxException error) {
                        throw new IllegalArgumentException(error);
                    }
        return String.join(File.pathSeparator, paths);
    }

    public JavaModuleResolver(Path sourceRoot, String classpath) throws IOException {
        this.sourceRoot = sourceRoot.toRealPath();
        this.classpath = classpath;
    }

    public Path sourceRoot() {
        return sourceRoot;
    }

    public String url(Path source) {
        try {
            return source.toRealPath().toUri().toString();
        } catch (IOException ignored) {
            return source.toAbsolutePath().normalize().toUri().toString();
        }
    }

    public synchronized Set<String> urls() throws IOException {
        return Set.copyOf(scan().keySet());
    }

    private String canonical(String url) {
        return url.startsWith("file:") ? this.url(Path.of(URI.create(url))) : this.url(sourceRoot.resolve(url));
    }

    @Override
    public synchronized Plugin resolve(String url) throws Exception {
        if (closed) throw new IllegalStateException("Resolver is closed");
        if (current == null && pending == null) current = compile();
        return (pending != null ? pending : current).resolve(canonical(url));
    }

    /**
     * 先编译并初始化全部源码,再让事务改动任何 fiber。
     */
    public synchronized Transaction beginReload() throws Exception {
        if (closed || pending != null) throw new IllegalStateException("Resolver closed or reload already running");
        pending = compile();
        return new Transaction(pending);
    }

    public final class Transaction implements AutoCloseable {
        /** 本事务编译出的新一代。 */
        private final Generation generation;
        /** 事务是否已结束(commit 或放弃都算)。 */
        private boolean finished;

        private Transaction(Generation generation) {
            this.generation = generation;
        }

        public void commit() {
            synchronized (JavaModuleResolver.this) {
                if (finished) return;
                current = generation;
                pending = null;
                finished = true;
            }
        }

        @Override
        public void close() {
            synchronized (JavaModuleResolver.this) {
                if (!finished) {
                    pending = null;
                    finished = true;
                }
            }
        }
    }

    private record Source(Path path, String name, String text) {
    }

    private Map<String, Source> scan() throws IOException {
        Map<String, Source> sources = new LinkedHashMap<>();
        try (var files = Files.walk(sourceRoot)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String text = Files.readString(file);
                Matcher matcher = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;").matcher(text);
                String packageName = matcher.find() ? matcher.group(1) + "." : "";
                String simple = file.getFileName().toString().replaceFirst("\\.java$", "");
                sources.put(url(file), new Source(file, packageName + simple, text));
            }
        }
        return sources;
    }

    @Override
    public synchronized Set<String> imports(String url) {
        try {
            Map<String, Source> sources = scan();
            Source source = sources.get(canonical(url));
            if (source == null) return Set.of();
            Set<String> dependencies = new LinkedHashSet<>();
            // 保守的源码引用图:多连边只会多触发重载,绝不会复用陈旧类。
            for (var entry : sources.entrySet()) {
                if (entry.getValue() == source) continue;
                String name = entry.getValue().name();
                String simple = name.substring(name.lastIndexOf('.') + 1);
                if (Pattern.compile("\\b" + Pattern.quote(simple) + "\\b").matcher(source.text()).find())
                    dependencies.add(entry.getKey());
            }
            return Set.copyOf(dependencies);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private Generation compile() throws Exception {
        Map<String, Source> sources = scan();
        if (sources.isEmpty()) throw new IllegalArgumentException("No Java sources in " + sourceRoot);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("HMR requires a JDK, not a JRE");
        Path output = Files.createTempDirectory("cordis-module-");
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var units = files.getJavaFileObjectsFromPaths(sources.values().stream().map(Source::path).toList());
            boolean success = Boolean.TRUE.equals(compiler.getTask(null, files, diagnostics,
                    List.of("-proc:none", "-classpath", classpath, "-d", output.toString()), null, units).call());
            if (!success)
                throw new IllegalArgumentException("Module compilation failed:\n" + String.join("\n", diagnostics.getDiagnostics().stream().map(Object::toString).toList()));
            Set<String> names = new HashSet<>();
            sources.values().forEach(source -> names.add(source.name()));
            URLClassLoader classes = new URLClassLoader(new URL[]{output.toUri().toURL()}, Plugin.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    synchronized (getClassLoadingLock(name)) {
                        boolean local = names.stream().anyMatch(n -> name.equals(n) || name.startsWith(n + "$"));
                        if (!local) return super.loadClass(name, resolve);
                        Class<?> type = findLoadedClass(name);
                        if (type == null) type = findClass(name);
                        if (resolve) resolveClass(type);
                        return type;
                    }
                }
            };
            Generation generation = new Generation(output, classes, sources);
            generations.add(generation);
            return generation;
        } catch (Exception error) {
            delete(output);
            throw error;
        }
    }

    private static final class Generation implements AutoCloseable {
        /** 本代编译产物的临时目录(close 时删除)。 */
        final Path output;
        /** 本代独立的 ClassLoader:Cordis API 委托宿主,源码类只认本代。 */
        final URLClassLoader classes;
        /** url → 源文件(依赖图与陈旧检测用)。 */
        final Map<String, Source> sources;
        /** url → 已实例化的插件(同一代内复用,避免重复装载)。 */
        final Map<String, Plugin> plugins = new HashMap<>();

        Generation(Path output, URLClassLoader classes, Map<String, Source> sources) {
            this.output = output;
            this.classes = classes;
            this.sources = sources;
        }

        Plugin resolve(String url) throws Exception {
            if (plugins.containsKey(url)) return plugins.get(url);
            Source source = sources.get(url);
            if (source == null) throw new IllegalArgumentException("Module not found: " + url);
            Object instance = Class.forName(source.name(), true, classes).getDeclaredConstructor().newInstance();
            if (!(instance instanceof Plugin plugin))
                throw new IllegalArgumentException("Module does not implement Plugin: " + url);
            plugins.put(url, plugin);
            return plugin;
        }

        @Override
        public void close() throws IOException {
            classes.close();
            delete(output);
        }
    }

    private static void delete(Path directory) throws IOException {
        try (var files = Files.walk(directory)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    /**
     * 必须等本解析器加载的所有 fiber 都撤销完,才能关闭。
     */
    @Override
    public synchronized void close() throws IOException {
        closed = true;
        IOException failure = null;
        for (Generation generation : generations)
            try {
                generation.close();
            } catch (IOException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        generations.clear();
        current = pending = null;
        if (failure != null) throw failure;
    }
}
