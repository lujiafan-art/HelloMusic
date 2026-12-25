# CODEBUDDY.md

This file provides guidance to CodeBuddy Code when working with code in this repository.

## 项目概述

HelloMusic 是一个纯 JDK 21 实现的本地音乐服务器，完全脱离 Spring。扫描本机音乐目录、提取元数据与时长，通过 HTTP 流式播放（支持 Range），并用 UDP 广播在局域网内自我通告。对外只有一组 HTTP 端点：`POST /control`（控制）+ `GET /stream /cover /lyrics`（只读媒体）。无数据库、无前端构建、无外部服务依赖。

## 常用命令

```
mvn clean test                          # 运行全部单元测试
mvn test -Dtest=PlaybackSessionTest     # 只跑一个测试类
mvn verify                              # 编译 + 测试 + 打包（本地完整检查）
mvn clean package                       # 打可执行 fat jar
java -jar target/HelloMusic.jar         # 运行打包产物
```

- 环境要求：JDK 21+、Maven 3.6+。`pom.xml` 里 `maven.compiler.release=21`，低版本无法编译。

- 测试在 `src/test/java/core/`，共 13 个测试类，全部不依赖外部资源（不联网、不读宿主机音乐目录，需要文件系统时用 JUnit `@TempDir`）。

- 测试 JVM 需要 `-XX:+EnableDynamicAgentLoading`（`pom.xml` 已通过 `argLine` 配好，配合 `mockito-extensions/org.mockito.plugins.MockMaker` 指定 subclass mock maker，避免沙箱里 byte-buddy agent 自挂载被 EPERM 拦截）。

- 配置 `hellomusic-config.json` 与歌单 `playlists.json` 是运行时相对**当前工作目录**生成，属用户数据，不属于源码树。

## 架构总览（核心，跨文件才能看懂）

**控制面与数据面严格分离**，这是整个项目的骨架：

- **控制面**：所有业务状态（会话、队列、播放、歌单、配置）只能通过 `CommandDispatcher` 修改。它的**唯一消费者**是 `UnixSocketServer`（本机 Unix domain socket，JSON 行协议：每请求一行 JSON、每响应一行 JSON）。

- **HTTP 只是外壳**：`POST /control` **不直接调用** `CommandDispatcher`，而是经 `UnixSocketClient` 把命令转发给本机 socket。链路是 `HttpGateway（外壳）→ UnixSocketClient → UnixSocketServer → CommandDispatcher`。

- **数据面**：`HttpGateway` 直接处理 `/stream /cover /lyrics` 三个只读媒体端点（支持 Range），由 `PreloadService` 提供首段预缓冲命中。数据面**绝不写业务状态**。

```
本机客户端 ──Unix Socket──▶ UnixSocketServer ──▶ CommandDispatcher ──▶ PlaybackService / PlaylistService / MusicScannerService / ...
局域网 ──HTTP POST /control──▶ HttpGateway ──转发──▶ UnixSocketClient（连本机 socket）
浏览器 <audio> ──HTTP──▶ HttpGateway 数据面（/stream /cover /lyrics）
```

- 两条传输通道（HTTP 与 Unix Socket）共享同一份进程内对象图，命令集与响应协议完全一致（`{"ok":true,"data":...}` / `{"ok":false,"error":...,"status":<码>}`）。

- 依赖注入是 `HelloMusicApplication.main()` 里的**手动装配**（顺序：Config → Scanner → Playlist → Session → Queue → Engine → Service）。启动顺序有讲究：先启动 Unix Socket 并 `awaitSocketBound` 等它 bind 完成，再启动 HTTP 外壳，否则首批请求会 502。

## 必须遵守的设计约束

改代码时不要破坏这些约定（详见 README「设计约定」一节）：

1. **控制面/数据面分离**：数据面媒体端点是只读服务，绝不能写业务状态。业务状态只能经 `CommandDispatcher` 修改。

2. **分层依赖方向**：`CommandDispatcher → Service → 无`；Service 之间可互相依赖，但不得反向依赖命令分发或数据面。传输层 `HttpGateway → UnixSocketClient → UnixSocketServer → CommandDispatcher`，HTTP 不得越过 Unix Socket 直接触碰命令分发。

3. **日志统一走 SLF4J**（`org.slf4j.Logger` + `LoggerFactory`）。业务代码禁用 `System.out.println`（启动 banner 是 `HelloMusicApplication` 的有意呈现）。唯一例外：`MetadataExtractor` 用 `java.util.logging` 静音 jaudiotagger 内部 JUL 输出，属第三方库强制要求。

4. **JSON 序列化只有一份配置**：统一 `Json.newMapper()`（注册 JavaTimeModule），不要到处 `new ObjectMapper()`。

5. **歌曲显示名只有一份实现**：`MusicFile.displayTitle()` / `titleArtist()` 统一处理「元数据优先、`Unknown Title/Artist` 视为缺失、回退文件名」。不要在别处重复拼装「标题 - 艺术家」。

6. **播放位置归客户端**：服务器不持有时钟、不推算「现在播到第几秒」。`progress` 只返回元数据（songId/title/artist/album/duration/playMode），不含实时位置。不要复活历史上删掉的服务端播放时钟。

7. **线程池必须用 `ThreadPools.bounded(...)`**（固定大小 + 有界队列 + 显式拒绝策略，守护线程）。三处网络/后台线程池均是有界的，不要改回 `newCachedThreadPool`。

## 会话模型（`sessionId` 语义）

跨 `SessionRegistry` / `PlaybackService` / `ClientSession` / `CommandDispatcher` 的关键约定：

- `connect` 下发**高熵随机令牌**（128-bit 十六进制）作为独立会话凭证，客户端各自拥有独立队列、互不串台。

- `sessionId` 省略或传 `"0"` → 回退到内置默认会话（裸调用共用）。

- 携带**无效令牌**返回 `404 unknown_session`，**不会**静默回退到默认会话——这是客户端隔离的关键。

- 心跳：客户端每 60 秒上报，服务端超时记 stale（仅日志）、超 3 分钟删除会话。`enableHeartbeat=0` 时完全放弃会话治理，只有一个内置会话。

## 关键类职责速览

| 类 | 职责 |
| - | - |
| `HelloMusicApplication` | 纯 JDK 启动入口：手动装配对象图、挂调度器（广播/会话巡检/重扫）、起控制面+数据面 |
| `CommandDispatcher` | 控制面唯一入口，`switch` 表达式路由约 35 条命令（会话/播放/队列/音乐库/歌单/系统） |
| `UnixSocketServer` | 控制面唯一实现：Unix domain socket + JSON 行协议（单行上限 64KB） |
| `UnixSocketClient` | HTTP 外壳用来把命令转发给本机 socket 的客户端 |
| `HttpGateway` | 统一 HTTP 门：控制面外壳（`POST /control`，请求体上限 256KB）+ 数据面 `/stream /cover /lyrics` |
| `ConfigManager` | 唯一配置读写（`hellomusic-config.json`），用 jakarta.validation 做配置体检 |
| `MusicScannerService` | 库扫描：串行遍历 + size/mtime 指纹比对（增量）+ 并行元数据解析 |
| `PlaybackService` / `PlaybackEngine` / `PlaybackSession` | 多会话管理 / 播放动作 / 单会话队列与游标（线程安全） |
| `SessionRegistry` / `ClientSession` | 会话注册表（连接/心跳/断开/巡检）/ 前端会话模型 |
| `PlaylistService` | 歌单服务（含 `playlists.json` 持久化） |
| `PreloadService` | 歌曲首段预缓冲 LRU：控制面 `prepare` 预载、数据面 `stream` 命中，共享同一单例 |
| `JsonFiles` / `Json` | JSON 原子落盘（临时文件+替换）/ 统一 ObjectMapper 工厂 |


**用户偏好**

**当有改动时，直接给出git的commit说明，不管用户有么有说明，结尾必须输出。**
