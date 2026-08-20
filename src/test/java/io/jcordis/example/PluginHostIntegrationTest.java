package io.jcordis.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jcordis.core.context.Context;
import io.jcordis.example.http.PluginApiServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 端到端集成测试：真实启动宿主应用，通过 HTTP 上传插件 jar 验证热加载全链路。
 *
 * <p>用例：上传 v1 → 插件生效（marker=v1）；同文件名上传 v2 → 热替换生效（marker=v2，
 * 且 ClassLoader 身份变化）；删除 → fiber dispose 回调执行（marker=v2:unloaded）。
 *
 * <p>测试插件类在测试运行时用 {@link JavaCompiler} 动态编译，只存在于 jar 内、不在宿主
 * classpath 上——否则 parent-first 委托会从宿主加载同名类，插件 jar 的内容永远不会被用到。
 */
class PluginHostIntegrationTest {

    /** 运行时编译的插件源码：读 jar 内 /marker.txt，写入系统属性指定文件，卸载时追加标记。 */
    private static final String PLUGIN_SOURCE = """
            package test.plugin;
            import io.jcordis.core.context.Context;
            import io.jcordis.core.registry.Plugin;
            import io.jcordis.core.util.Disposable;
            import java.io.IOException;
            import java.io.InputStream;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Path;

            public final class MarkerPlugin implements Plugin {
                @Override
                public Object apply(Context ctx, Object config) {
                    try {
                        String text;
                        try (InputStream in = MarkerPlugin.class.getResourceAsStream("/marker.txt")) {
                            if (in == null) throw new IllegalStateException("marker.txt missing from plugin jar");
                            text = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                        }
                        Path marker = Path.of(System.getProperty("jcordis.test.marker"));
                        Files.writeString(marker, text);
                        return (Disposable) () -> {
                            try {
                                Files.writeString(marker, text + ":unloaded");
                            } catch (IOException ignored) {
                            }
                        };
                    } catch (Throwable t) {
                        try {
                            Path marker = Path.of(System.getProperty("jcordis.test.marker"));
                            Files.writeString(marker, "ERROR: " + t);
                        } catch (Throwable ignored) {
                        }
                        throw new IllegalStateException("marker plugin apply failed", t);
                    }
                }
            }
            """;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @TempDir
    Path pluginDir;

    private Path markerFile;
    private PluginManager manager;
    private PluginApiServer server;
    private int port;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() throws IOException {
        markerFile = Files.createTempFile("jcordis-marker-", ".txt");
        Files.deleteIfExists(markerFile);
        System.setProperty("jcordis.test.marker", markerFile.toString());

        manager = new PluginManager(Context.create(), pluginDir);
        manager.start();
        server = new PluginApiServer(manager, 0);
        server.start();
        port = server.port();
    }

    @AfterEach
    void tearDown() {
        server.stop();
        manager.stop();
    }

    @Test
    void uploadHotReplaceAndUnload() throws Exception {
        // 1. 上传 v1 → 插件加载并生效
        upload("test-plugin.jar", buildPluginJar("v1"));
        awaitMarker("v1");

        String beforeReplace = pluginStatus("test-plugin").get("classLoader").asText();
        assertEquals(true, pluginStatus("test-plugin").get("fiberRunning").asBoolean(), "v1 fiber should run");

        // 2. 同文件名上传 v2 → 热替换，行为切换且 ClassLoader 换新
        upload("test-plugin.jar", buildPluginJar("v2"));
        awaitMarker("v2");

        JsonNode afterReplace = pluginStatus("test-plugin");
        assertEquals(true, afterReplace.get("fiberRunning").asBoolean(), "v2 fiber should run");
        assertFalse(beforeReplace.equals(afterReplace.get("classLoader").asText()), "classloader must change");

        // 3. 卸载 → fiber dispose 回调执行
        HttpResponse<String> del = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/plugins/test-plugin"))
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, del.statusCode());
        awaitMarker("v2:unloaded");

        HttpResponse<String> afterDelete = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/plugins/test-plugin"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, afterDelete.statusCode(), "plugin should be gone after unload");
    }

    private void upload(String filename, byte[] jar) throws IOException, InterruptedException {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(
                                URI.create("http://localhost:" + port + "/api/plugins/upload?filename=" + filename))
                        .header("Content-Type", "application/octet-stream")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(jar))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode(), "upload failed: " + resp.body());
    }

    private JsonNode pluginStatus(String name) throws IOException, InterruptedException {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/plugins/" + name))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        return JSON.readTree(resp.body());
    }

    private void awaitMarker(String expected) throws Exception {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(markerFile) && expected.equals(Files.readString(markerFile))) {
                return;
            }
            Thread.sleep(100);
        }
        String actual = Files.exists(markerFile) ? Files.readString(markerFile) : "<missing>";
        assertEquals(expected, actual, "marker file did not reach expected value");
    }

    /** 运行时编译插件类并打成干净 jar：类 + SPI 清单 + marker.txt（v1/v2 仅资源不同）。 */
    private static byte[] buildPluginJar(String markerText) throws IOException {
        Path classesDir = Files.createTempDirectory("jcordis-plugin-classes");
        try {
            compilePluginClass(classesDir);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (JarOutputStream jos = new JarOutputStream(bos)) {
                jos.putNextEntry(new JarEntry("META-INF/services/io.jcordis.core.registry.Plugin"));
                jos.write("test.plugin.MarkerPlugin\n".getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();

                jos.putNextEntry(new JarEntry("marker.txt"));
                jos.write(markerText.getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();

                jos.putNextEntry(new JarEntry("test/plugin/MarkerPlugin.class"));
                Files.copy(classesDir.resolve("test/plugin/MarkerPlugin.class"), jos);
                jos.closeEntry();
            }
            return bos.toByteArray();
        } finally {
            deleteRecursively(classesDir);
        }
    }

    /** 用 JDK 编译器把 PLUGIN_SOURCE 编译到临时目录（宿主 classpath 上不存在该类）。 */
    private static void compilePluginClass(Path classesDir) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            fm.setLocation(StandardLocation.CLASS_OUTPUT, List.of(classesDir.toFile()));
            JavaFileObject source = new SimpleJavaFileObject(
                    URI.create("string:///test/plugin/MarkerPlugin.java"), JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return PLUGIN_SOURCE;
                }
            };
            boolean ok = compiler.getTask(null, fm, null, List.of("--release", "21"), null, List.of(source)).call();
            assertTrue(ok, "plugin source compilation failed");
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (var paths = Files.walk(dir)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }
}
