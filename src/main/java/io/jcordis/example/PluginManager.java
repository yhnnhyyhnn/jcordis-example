package io.jcordis.example;

import io.jcordis.core.context.Context;
import io.jcordis.core.event.EventOptions;
import io.jcordis.core.registry.Plugin;
import io.jcordis.core.util.Disposable;
import io.jcordis.loader.Entry;
import io.jcordis.loader.EntryOptions;
import io.jcordis.loader.Loader;
import io.jcordis.loader.include.JarWatcher;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 插件管理核心：封装 {@link Loader}，协调「HTTP 上传 → 目录落盘 → JarWatcher 热加载」链路。
 *
 * <p>热加载链路：上传的 jar 原地写入插件目录后，由 {@link JarWatcher} 统一处理（新 jar 走
 * {@link Loader#loadJar}，已注册 jar 变更走 {@link Loader#replaceJar}，替换失败自动回滚），
 * 每次成功处理后发出 {@code hmr/reload} 事件。本类监听该事件补齐条目（entry）生命周期——
 * jcordis 的 jar 加载只把插件注册进 {@code modules}，必须存在对应 entry 且 fiber 被拉起，插件
 * 的 {@code apply} 才会真正执行。
 */
public final class PluginManager {

    private final Context root;
    private final Loader loader;
    private final Path pluginDir;

    private Disposable watcher;
    private Disposable hmrListener;
    private final Map<String, CompletableFuture<Boolean>> uploadWaiters = new ConcurrentHashMap<>();
    private final Map<String, Object> pluginConfigs = new ConcurrentHashMap<>();
    private final Map<String, String> lastHashes = new ConcurrentHashMap<>();

    /** 一次上传的结果。 */
    public record UploadResult(String name, boolean existed, Path jar) {}

    public PluginManager(Context root, Path pluginDir) {
        this.root = root;
        this.loader = new Loader(root);
        this.pluginDir = pluginDir.toAbsolutePath();
        new io.jcordis.core.timer.TimerService(root);
    }

    public Loader loader() {
        return loader;
    }

    public Path pluginDir() {
        return pluginDir;
    }

    /** 启动：注册内置插件 → 监听 hmr/reload → 启动 jar 目录监听 → 补齐已有插件的条目。 */
    public void start() {
        registerBuiltins();
        hmrListener = root.on(
                "hmr/reload",
                (thisArg, args) -> {
                    if (args.length == 0 || !(args[0] instanceof String name)) {
                        return null;
                    }
                    onPluginReloaded(name);
                    return null;
                },
                EventOptions.of(false, true));
        watcher = new JarWatcher(loader, pluginDir).start();
        loader.modules.keySet().forEach(this::syncEntry);
    }

    /** 扫描宿主 classpath 上 SPI 声明的内置插件并注册进 {@code modules}，随系统启动加载。 */
    private void registerBuiltins() {
        for (Plugin plugin : ServiceLoader.load(Plugin.class, getClass().getClassLoader())) {
            String name = plugin.name() != null ? plugin.name() : builtinName(plugin.getClass());
            Plugin existing = loader.modules.putIfAbsent(name, plugin);
            if (existing == null) {
                root.logger("app").info("builtin plugin registered: " + name);
            } else {
                root.logger("app").warn("builtin plugin name conflict, skipped: " + name
                        + " (" + plugin.getClass().getName() + ")");
            }
        }
    }

    /** 内置插件默认名：SimpleName 去掉 Plugin 后缀并首字母小写（SamplePlugin → sample）。 */
    private static String builtinName(Class<?> clazz) {
        String simple = clazz.getSimpleName();
        String base = simple.endsWith("Plugin") ? simple.substring(0, simple.length() - "Plugin".length()) : simple;
        return base.isEmpty() ? simple : Character.toLowerCase(base.charAt(0)) + base.substring(1);
    }

    /** 停止：释放监听与目录监听，并卸载全部插件释放 jar 句柄。 */
    public void stop() {
        if (hmrListener != null) {
            hmrListener.dispose();
            hmrListener = null;
        }
        if (watcher != null) {
            watcher.dispose();
            watcher = null;
        }
        for (String name : List.copyOf(loader.modules.keySet())) {
            loader.unload(name);
        }
    }

    /**
     * 上传插件 jar：写入插件目录并等待 JarWatcher 完成热加载。
     *
     * <p>直接原地覆写目标文件（与 jcordis 自身 JarWatcher 测试同法）：Windows 上插件
     * 被类加载器打开时 jar 只共享写权限、不共享删除权限，rename/替换必失败，原地写是
     * 唯一可行路径；写入中途被 watcher 读到半截文件时由其 SHA-256 指纹 + 200ms 重试兜底。
     *
     * @param config 插件配置（任意 JSON 值），作为 entry 的 config 传给 {@code apply}
     */
    public UploadResult upload(byte[] bytes, String filename, Object config) {
        if (filename == null || !filename.endsWith(".jar")) {
            throw new IllegalArgumentException("filename must end with .jar");
        }
        if (bytes == null || bytes.length < 4 || bytes[0] != 'P' || bytes[1] != 'K') {
            throw new IllegalArgumentException("not a valid jar (missing zip magic)");
        }
        String name = filename.substring(0, filename.length() - ".jar".length());
        boolean existed = loader.modules.containsKey(name);
        if (config != null) {
            pluginConfigs.put(name, config);
            updateEntryConfig(name, config);
        }
        String hash = sha256(bytes);
        boolean contentUnchanged = hash.equals(lastHashes.get(name));
        lastHashes.put(name, hash);
        Path target = pluginDir.resolve(filename);
        try {
            Files.createDirectories(pluginDir);
            Files.write(target, bytes);
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot write plugin jar: " + describe(e), e);
        }

        if (contentUnchanged && loader.modules.containsKey(name)) {
            // 同内容重复上传：watcher 的 SHA-256 指纹会去重跳过，显式重载以响应用户操作
            sync(name, target);
            return new UploadResult(name, existed, target);
        }

        // 先注册 waiter 再等事件，避免 watcher 处理快于注册导致的事件丢失
        CompletableFuture<Boolean> waiter = new CompletableFuture<>();
        uploadWaiters.put(name, waiter);
        try {
            waiter.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            root.logger("app")
                    .warn("upload wait for " + name + " timed out, falling back to direct sync: " + e.getMessage());
            sync(name, target);
        } finally {
            uploadWaiters.remove(name);
        }
        return new UploadResult(name, existed, target);
    }

    /** 上传插件 jar（不带配置）。 */
    public UploadResult upload(byte[] bytes, String filename) {
        return upload(bytes, filename, null);
    }

    /** 卸载插件：移除相关条目（dispose fiber）→ 摘除注册并关闭 ClassLoader → 删除 jar 文件。 */
    public boolean unload(String name) {
        boolean existed = loader.modules.containsKey(name);
        for (Entry entry : List.copyOf(loader.entries())) {
            if (name.equals(entry.options.name)) {
                loader.remove(entry.id());
            }
        }
        loader.unload(name);
        pluginConfigs.remove(name);
        try {
            Files.deleteIfExists(pluginDir.resolve(name + ".jar"));
        } catch (IOException e) {
            root.logger("app").warn("cannot delete jar of " + name + ": " + e.getMessage());
        }
        return existed;
    }

    /** 从插件目录中的现有 jar 强制重新同步（重载）插件。 */
    public boolean reload(String name) {
        Path jar = pluginDir.resolve(name + ".jar");
        if (!Files.exists(jar)) {
            return false;
        }
        sync(name, jar);
        return true;
    }

    /** 列出全部插件状态（按名称排序）。 */
    public List<Map<String, Object>> list() {
        return loader.modules.keySet().stream()
                .sorted()
                .map(this::status)
                .toList();
    }

    /** 单个插件状态；未注册返回 {@code null}。 */
    public Map<String, Object> status(String name) {
        if (!loader.modules.containsKey(name)) {
            return null;
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", name);
        info.put("registered", true);
        Path jar = pluginDir.resolve(name + ".jar");
        info.put("jarFile", Files.exists(jar) ? jar.toString() : null);
        Entry entry = findEntry(name);
        if (entry != null) {
            info.put("entryId", entry.id());
            info.put("fiberRunning", entry.fiber != null && entry.loaded);
            info.put("fiberState", entry.fiber != null ? entry.fiber.state().name() : null);
        } else {
            info.put("entryId", null);
            info.put("fiberRunning", false);
            info.put("fiberState", null);
        }
        ClassLoader classLoader = loader.modules.get(name).getClass().getClassLoader();
        info.put("classLoader", classLoader.toString());
        return info;
    }

    /** hmr/reload 事件处理：补齐条目、拉起 fiber、完成等待中的上传。 */
    private void onPluginReloaded(String name) {
        syncEntry(name);
        CompletableFuture<Boolean> waiter = uploadWaiters.get(name);
        if (waiter != null) {
            waiter.complete(true);
        }
    }

    /** 确保插件存在对应条目；条目存在但 fiber 未拉起时刷新（loadJar 不重建 fiber）。 */
    private void syncEntry(String name) {
        Entry entry = findEntry(name);
        if (entry == null) {
            loader.create(
                    new EntryOptions.Builder()
                            .id("entry-" + name)
                            .name(name)
                            .config(pluginConfigs.getOrDefault(name, Map.of()))
                            .build(),
                    null);
        } else if (entry.fiber == null) {
            entry.refresh();
        }
    }

    /** 已加载插件的配置变更：更新条目 config 触发 fiber 重启（apply 收到新配置）。 */
    private void updateEntryConfig(String name, Object config) {
        Entry entry = findEntry(name);
        if (entry == null) {
            return;
        }
        EntryOptions options = new EntryOptions();
        options.config = config;
        loader.update(entry.id(), options, null);
    }

    private Entry findEntry(String name) {
        for (Entry entry : loader.entries()) {
            if (name.equals(entry.options.name)) {
                return entry;
            }
        }
        return null;
    }

    /** 直接同步加载/替换插件（上传超时兜底与 reload 共用）。 */
    private void sync(String name, Path jar) {
        if (loader.modules.containsKey(name)) {
            loader.replaceJar(jar, name);
        } else {
            loader.loadJar(jar, name);
        }
        syncEntry(name);
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // best effort
        }
    }

    private static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable cursor = t; cursor != null; cursor = cursor.getCause()) {
            if (!sb.isEmpty()) {
                sb.append(" <- ");
            }
            sb.append(cursor.getClass().getSimpleName()).append(": ").append(cursor.getMessage());
        }
        return sb.toString();
    }

    private static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
