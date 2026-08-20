# jcordis-example — jcordis 插件热加载宿主应用

基于 [jcordis](https://github.com/jcordis/jcordis)（Java 21 实现的 Cordis 元框架）开发的**插件宿主应用**：运行时通过 HTTP 接口**动态上传**基于 jcordis 开发的插件 jar，立即热加载生效——无需重启进程。

## 功能

- **HTTP 上传即热加载**：`POST /api/plugins/upload` 上传插件 jar，新插件立即加载、同名 jar 自动热替换（新 PluginClassLoader + fiber 重建）
- **目录监听热替换**：jcordis `JarWatcher` 监听插件目录，jar 变更（SHA-256 指纹）自动热替换，失败自动回滚保留旧插件
- **完整卸载**：卸载时逆序执行插件 `apply` 返回的 Disposable（副作用清理）、关闭 ClassLoader、删除 jar
- **插件管理 API**：列表 / 状态（fiber 状态、ClassLoader 身份）/ 卸载 / 强制重载
- **零第三方框架**：HTTP 服务用 JDK 内置 `com.sun.net.httpserver` + 虚拟线程，整个应用只依赖 `jcordis-all`

## 环境要求

- JDK 21+
- Maven 3.9+（本地仓库 `D:\mvn_repository` 已含 `io.jcordis:jcordis-all:0.1.0-SNAPSHOT`）

## 构建与运行

```bash
mvn clean package          # 构建宿主，产出 target/jcordis-example-1.0.0.jar（含全部依赖）
java -jar target/jcordis-example-1.0.0.jar [--port=8080] [--plugins-dir=./plugins]

cd plugins && mvn package  # 构建插件套件（hello / timer / event 三个插件 jar）
```

启动后插件目录会被自动监听；已有 jar 在启动时自动加载。

## HTTP API

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/health` | 存活探针 |
| GET | `/api/plugins` | 插件列表（含 fiber 状态 / ClassLoader 身份） |
| POST | `/api/plugins/upload?filename=xxx.jar` | 上传插件 jar（`application/octet-stream` body）并热加载/热替换 |
| POST | `/api/plugins/upload?filename=xxx.jar&config={...}` | 同上，并附带插件配置（URL 编码的 JSON，作为 `apply` 的 config 传入；已加载插件则触发配置热更新） |
| GET | `/api/plugins/{name}` | 单个插件状态 |
| DELETE | `/api/plugins/{name}` | 卸载插件并删除 jar |
| POST | `/api/plugins/{name}/reload` | 从目录现有 jar 强制重载 |

## 插件套件（plugins/）

| 插件 | 演示点 | 验证方法 |
|---|---|---|
| `hello-plugin` | 生命周期日志 + 配置读取 | 上传后日志出现 `hello, jcordis!`；带 `config` 上传问候语变化 |
| `timer-plugin` | TimerService 周期任务（时间可组合性） | 上传后每 2s 一条 `tick`；热替换/卸载后旧 timer 自动取消 |
| `event-plugin` | 事件系统（跨插件观察） | 上传后监听 `hmr/reload`；再上传/替换其他插件时立即打印 `heard hmr/reload: xxx` |

每个插件是独立 Maven 项目（`plugins/<name>/`），依赖 `jcordis-core`（provided），jar 只含插件类 + `META-INF/services/io.jcordis.core.registry.Plugin` SPI 清单。

## 手动验证步骤

```bash
# 1. 构建并启动宿主
mvn clean package
java -jar target/jcordis-example-1.0.0.jar --port=8080

# 2. 构建插件
cd plugins && mvn package && cd ..

# 3. 逐个上传（控制台立即输出插件日志）
curl -X POST --data-binary "@plugins/event-plugin/target/event-plugin-1.0.0.jar" \
     "http://localhost:8080/api/plugins/upload?filename=event-plugin.jar"
curl -X POST --data-binary "@plugins/hello-plugin/target/hello-plugin-1.0.0.jar" \
     "http://localhost:8080/api/plugins/upload?filename=hello-plugin.jar&config=%7B%22greeting%22%3A%22hello%22%7D"
curl -X POST --data-binary "@plugins/timer-plugin/target/timer-plugin-1.0.0.jar" \
     "http://localhost:8080/api/plugins/upload?filename=timer-plugin.jar"
#     → 每 2s 一条 "tick"，event-plugin 同步打印 "heard hmr/reload"

# 4. 热替换：改 timer-plugin 源码（如 message 改 "tock"、intervalMs 改 1000）后重新打包，再上传同名 jar
#     → 旧 timer 取消（"timer cancelled by fiber"），立即以新频率/新内容 tick

# 5. 配置热更新：hello-plugin 带新 config 重新上传
#     → "hello, jcordis!" 变为新问候语

# 6. 卸载 / 查看状态
curl -X DELETE http://localhost:8080/api/plugins/timer-plugin
curl http://localhost:8080/api/plugins
```

也可以直接把 jar 拷入插件目录（`--plugins-dir` 指定），JarWatcher 自动检测并热加载。

## 开发一个插件

插件是独立的 Maven 项目，契约（与 jcordis `create-plugin` 脚手架一致）：

1. 依赖 `jcordis-core` / `jcordis-loader`，**scope=provided**（运行时由宿主提供，jar 保持干净）
2. 实现 `io.jcordis.core.registry.Plugin`：`apply(Context ctx, Object config)`，可返回 `Disposable` 作为卸载时的副作用清理
3. 在 `META-INF/services/io.jcordis.core.registry.Plugin` 中写插件类全名（SPI 发现）
4. `mvn package` 产出干净 jar，上传即可

参考 `D:\code\test\jcordis\examples\demo-plugin`。

## 热加载原理

```
HTTP 上传 ──► 原地覆写 plugins/{name}.jar（Windows 兼容：类加载器持有 jar 时仅共享写权限，
              rename/替换会 AccessDenied，jcordis 自身测试亦采用原地写）
      │
      ▼
JarWatcher（WatchService + SHA-256 指纹）
      │  新 jar  → Loader.loadJar（SPI 发现 + 独立 PluginClassLoader）
      │  变更    → Loader.replaceJar（新 ClassLoader 先验证，成功才 swap，失败回滚）
      ▼
hmr/reload 事件 ──► 宿主补齐 entry 并拉起 fiber（apply 执行，插件生效）
      │
      ▼
卸载 ──► fiber disposeAsync（Disposable 逆序执行）→ 摘注册 → ClassLoader.close → jar 删除
```

要点：每插件独立 `PluginClassLoader`（parent-first），丢弃 ClassLoader 即类卸载；框架类与三方库单实例、版本恒等于宿主。

## 测试

```bash
mvn test
```

集成测试 `PluginHostIntegrationTest` 真实启动应用，用 JDK `JavaCompiler` 在运行时编译测试插件（避免 parent-first 从宿主加载同名类），验证：上传 v1 生效 → 同名上传 v2 热替换（行为切换 + ClassLoader 变化）→ 卸载时 dispose 回调执行。
