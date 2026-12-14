# MultiPaper 26.3 RC5

MultiPaper 让多台 Minecraft Java 服务器共同运行同一个世界。每台后端加载附近玩家需要的区块，Master 协调区块归属和世界存档。同一区块可以由多台后端缓存，由其中一台负责每个游戏刻的模拟。

这个分支为性能不同的服务器加入了**区块热度调度**。例如，玩家聚集的主城与附近人少的区域可以由不同后端负责。Master 综合玩家近期停留情况、过去一天的活动趋势、服务器性能等级、TPS 和每刻耗时，从已申请该区块的后端中选择合适的节点。

- **冷热分级**。区块分为冷、温、热三级。独立运行的 Master 每分钟保存一次热度，重启时会计入停机期间的衰减。
- **在线迁移**。启用后，玩家可以留在原服务器。当前节点保存区块，Master 复核写入结果与候选节点，再移交模拟权限。
- **按需启用**。默认沿用先到先得的分配方式。管理员可配置各后端的性能等级，并单独开启在线迁移。详见[调度配置](#optional-chunk-activity-scheduling)。

**验证状态**（2026-12-14）　这是面向独立测试世界的开发版本。本机三后端测试验证了冷热区块分配。修复卸载时的保存顺序后，本机双后端测试覆盖了在线迁移、两次改写后卸载并跨节点重载、整组正常重启和两名玩家交换节点登录。箱子槽位与 Master 区域文件一致，背包、末影箱和经验等级均匹配，测试日志中未发现区块拒写。跨物理主机高负载场景尚待验证。

本分支沿用项目的 [GPLv3](LICENSE.txt) 和 [Master 模块的 MIT 许可证](MultiPaper-Master/LICENSE.txt)。

## Web 实时区块调度控制台

控制台随独立 Master 打包，默认关闭。使用同一版本的 Master 和后端，在各自的工作目录中启动。下面以两台已配置好 Master 地址、注册名分别为 `rc5-a` 和 `rc5-b` 的后端为例。

```sh
# Master
java -Dmultipaper.consolePort=29580 -Dmultipaper.chunkTiers=rc5-a=2,rc5-b=3 -Dmultipaper.liveMigration=true -jar multipaper-master-3.0.0.jar 35353

# 每台后端
java -Dmultipaper.samplePlayerChunks=true -Dmultipaper.consolePositions=true -Dmultipaper.liveMigration=true -jar multipaper-paperclip-26.3-RC5.jar nogui
```

在 Master 所在机器打开 [本机控制台](http://127.0.0.1:29580/)。控制台只读，仅绑定 IPv4 回环地址。同机用户可读取控制台数据。玩家位置上报默认关闭，开启后每秒发送本地玩家的名字、身份标识、世界与方块坐标，页面只展示在线且最近 5 秒有上报的玩家。关闭位置上报后仍可独立启用匿名热度采样。

- 切换世界，拖动地图平移，滚轮缩放。点击区块查看热度与模拟节点，点击玩家跳到其所在区块。玩家连接的后端与区块模拟节点可能不同。
- 地图显示中心周围最多 97 × 97 个已分配区块。顶部已分配区块数覆盖所有世界，热点数只计算当前视区。
- 每秒刷新一次，可暂停。曲线显示打开页面以来最近 60 秒的 TPS 或平滑 MSPT。暂停期间不补采曲线。
- 迁移列表保留本次 Master 运行中最近 100 次主动交接请求。点击记录定位区块。超过 10 秒未确认的请求显示为超时。普通卸载后的归属交替不计入主动迁移。

## English overview

[![Discord](https://img.shields.io/discord/937309618743427113.svg?color=738ad6&label=Join%20the%20Discord%20server&logo=discord&logoColor=ffffff)](https://discord.gg/dN3WCZkSRV)

**The Minecraft Java Edition 26.3 port is an RC5 development build.** Use a
disposable world for evaluation. The port still tracks open chest persistence
and cross-backend inventory issues.

26.3 [Purpur](https://github.com/PurpurMC/Purpur) fork that enables a server admin
to scale a single world across multiple servers. Multiple MultiPaper servers run
the same world and use a MultiPaper-Master to coordinate with each other and
store server data. While the MultiPaper-Master is usually run as a standalone
server, it can also be run as a BungeeCord or Velocity plugin, which has some benefits
including being able to send players to the least busy server when they
join.

MultiPaper architecture:

- Works like a CDN
    - Each server caches chunks that are needed by the players it's serving
    - The servers keep each others' caches in sync with each other
    - The servers work together to ensure every chunk gets ticked
    - Does not require BungeeCord or Velocity, just some load balancing method to evenly
      distribute players across the servers

- MultiPaper-Master
    - Stores the world files and data
    - Coordinates the servers
        - Assigns chunk ticking to the first requester by default, with optional activity and load scheduling
    - Runs as a standalone process
        - For your convenience, it can also run as a BungeeCord or Velocity plugin

![MultiPaper diagram](assets/multipaper-diagram.jpg)

How chunk syncing works:

- When a server reads a chunk, it asks the Master to load the chunk from the
  region file. If another server has ownership of the chunk, the Master will
  notify the server to request the chunk from that server instead, so that it
  gets the most up-to-date copy.
- When the server wants to tick an unowned chunk, it won't, but will instead
  send a request to the Master to take ownership of it. If ownership is
  granted, the chunk will be ticked on next tick. If ownership is denied since
  another server owns it, the server will keep the chunk in sync with that
  server.
- A chunk may be loaded on a server but have no owner if it's outside the
  simulation distance. This is because the chunk won't be ticked by any server.
- When a server has a chunk loaded into memory, it will subscribe to any
  changes made within that chunk. This means if any server changes a block
  inside the chunk, it will be updated on all servers subscribed to that chunk.

## The use case

For servers that wish to maintain all vanilla mechanics while scaling up,
MultiPaper is for you. Usually when a Minecraft server chooses to scale their
player count up, they have to sacrifice various mechanics such as render
distance, mob spawning, and redstone.

With MultiPaper, there is no need to ruin the vanilla experience. All you need
are new servers when you wish to scale. Instead of having 1 server handling
100 players, you can have 10 servers handling 10 players each. This allows you
to keep expensive vanilla mechanics like a large render distance, mob farms,
and massive redstone contraptions.

### It can scale

Perhaps 100 players isn't enough for you. You want to push the limits of your
Minecraft server to the extreme with upwards of 1000 players online at once.
Well, MultiPaper is also for you. With its ability to horizontally scale,
the hardware's the limit.

## Commands
MultiPaper includes a few commands mainly for debug purposes:

`/servers`  
List all servers running on this MultiPaper cluster. Includes performance
indicators such as TPS, tick duration, and player count.

`/slist`  
List all online players and what server they're on.

`/mpdebug`  
Toggle a debug visualisation showing chunks that your server is ticking (aqua)
and chunks being ticked by another server (red). The server ticking the chunk
you are standing in is displayed above the action bar.

`/mpmap`  
Show a map of nearby chunks and which server owns them. Up represents north. If
your server owns the chunk, the chunk is shown as aqua. If another server owns
the chunk, it's shown as red. If the chunk is in memory but not within
simulation range on your server, it's shown as white. Chunks not loaded on your
server are shown as grey.

## Setting up MultiPaper
  * Build the 26.3 server and MultiPaper-Master together from the same checkout
    using the [build instructions](#building). Use the matching pair on every
    node. The Master 3.0 protocol requires the corresponding 26.3 backends.
  * Place your worlds inside the directory being used for MultiPaper-Master
  * Start the MultiPaper-Master by either:
    * Standalone: `java -jar multipaper-master.jar <port> [optionalProxyPort]`
    * BungeeCord plugin: Set the port in `plugins/MultiPaperProxy/config.yml`
    * Velocity plugin: Set the port in `plugins/multipaper-velocity/config.toml`
  * In each MultiPaper server:
    * Run the server once the generate the config file `multipaper.yml`
    * Put the name of the server used in the BungeeCord or Velocity config into `master-connection.my-name`
      * If you're not using BungeeCord or Velocity, just make it some unique identifier
      * eg. `survival1`
    * Put the address and port of the MultiPaper-Master in `master-connection.master-address`
      * eg. `localhost:35353`

### Command line options

Command line options are provided that allow the config files server.properties,
spigot.yml, paper.yml, and multipaper.yml to be overridden for easier
scalability. For example:

```bash
java \
  -Dmultipaper.master-connection.my-name=server1 \
  -Dmultipaper.master-connection.master-address=127.0.0.1:35353 \
  -Dproperties.view-distance=16 \
  -Dpaper.global.proxies.proxy-protocol=true \
  -Dspigot.world-settings.default.entity-tracking-range.players=128 \
  -Dmultipaper.sync-settings.files.files-to-sync-on-startup="myconfigfile.yml;plugins/MyPlugin.jar" \
  -jar multipaper-paperclip-26.3-RC5.jar nogui
```

## The built-in proxy
MultiPaper provides a proxy (like Bungeecord or Velocity) that can be used to
hide the multipaper servers behind a single address. The proxy automatically
selects the multipaper server with the lowest load and forwards the player
to it. The proxy provides no extra features and is designed to be as fast and
light-weight as possible. When using the proxy, you will need to set
`bungeecord` to `true` in the multipapers' `spigot.yml`.

This proxy is only available when running a standalone MultiPaper-Master
installation and can be started by specifying a port for it to listen on:

`java -jar multipaper-master.jar <port> [proxy port]`

For example, to run the MultiPaper-Master on port 35353 and the proxy on port
25565, you'd run:

`java -jar multipaper-master.jar 35353 25565`
  
## Using MultiPaper with plugins
For a plugin to work with MultiPaper, it needs to support multiple servers. A
good indication of this, but not a guarantee, is if a plugin uses a MySQL
database.

### Developing a plugin for MultiPaper
To make a plugin compatible with MultiPaper, no data must be stored on the
server itself and must instead be stored on an external server such as a MySQL
database.

Some other things to look out for:

  * Caches can prevent the plugin from getting the most up-to-date data.
  * `PlayerJoinEvent` and `PlayerQuitEvent` will only be called on one server,
    however other events for the player could be called on any server.
  * `Bukkit.broadcastMessage` will send the message to all players on all
    MultiPaper servers.
  * `Bukkit.getOnlinePlayers` will return the players only on your server. Use
    `Bukkit.getAllOnlinePlayers` to get the players across all servers.
  * You can use `Player.isLocalPlayer`, `Chunk.isLocalChunk`, 
    `Location.isChunkLocal`, `Entity.isInLocalChunk`, `Block.isInLocalChunk`
    to check if its being managed by your server.

### Using the MultiPaper API as a dependency

If you want your plugin to still support regular Spigot and Paper servers, we
recommend using [MultiLib](https://github.com/MultiPaper/MultiLib) instead.

After applying the patches, run `./gradlew :multipaper-api:publishToMavenLocal`
to install the 26.3 API locally. In a plugin's Gradle build:

```groovy
repositories {
  mavenLocal()
}

dependencies {
  compileOnly "puregero.multipaper:multipaper-api:26.3-RC5"
}
```

## Building
Requirements:
- You need `git` installed, with a configured user name and email. 
   On windows you need to run from git bash.
- Use JDK 25 to build and run the 26.3 binaries. The wrapper uses Gradle 9.8.0.

```bash
./gradlew applyAllPatches
./gradlew test
./gradlew :multipaper-server:createPaperclipJar :multipaper-master:shadowJar
```

The server JAR is in `multipaper-server/build/libs` and the Master JAR is in
`MultiPaper-Master/build/libs`. The active patches live under
`multipaper-api` and `multipaper-server`.

The 26.3 sources are based on BrickedBrickk's RC5 port at
[`bb79944`](https://github.com/BrickedBrickk/MultiPaper/tree/bb799447c42ebe37f7e5c96c0f1726c42ec552df).

## Publishing to maven local
Publish to your local maven repository with: `./gradlew publishToMavenLocal`

Note for mac users: The latest macOS version includes an incompatible version of
diff and you'll need to install a compatible one. Use `brew install diffutils`
to install it, and then reopen the terminal window.

If `diff --version` returns the following, it is incompatible and will not work:
```
Apple diff (based on FreeBSD diff)
```

### Optional chunk activity scheduling

Added 2026-12-13. Start Master first, then all backends from the same build.
Place these JVM options before `-jar`. Replace the names with your registered server names.

* Master: `-Dmultipaper.chunkTiers=archive=1,regular=2,compute=3`
* Each backend: `-Dmultipaper.samplePlayerChunks=true`

For cooperative live migration, also set `-Dmultipaper.liveMigration=true` on Master
and each participating backend. All features default to off. Upgrade Master before
enabling either backend flag. Older Masters cannot decode the new messages.
To roll back, disable both backend flags first, then remove the Master options.

Each sampling backend reports the world and chunk coordinates of each local player
about once per second. Remote replicas are excluded. Each sample adds one point to
two counters with half-lives of 60 seconds and 24 hours. The score is the larger
of the short counter and the long counter divided by 60. Master keeps the 65,536
most recently sampled chunks across worlds, atomically replacing `chunk-heat.bin`
every minute and on normal shutdown. Downtime counts toward decay. A corrupt
checkpoint stops startup. Restore a known good copy or move the file aside to
restart with empty history. A crash can lose samples since the last checkpoint.

| Score | Activity | Preferred server tier |
| --- | --- | --- |
| Below 5 | Cold | 1 |
| 5 to below 30 | Warm | 2 |
| 30 or more | Hot | 3 |

Unlisted backends default to tier 2. Each tier of distance costs 10 points.
Master smooths tick duration with a 5% weight for the latest sample. It adds 4
points at 35 ms, 15 at 42 ms or below 18 TPS, and 30 at 50 ms or below 16 TPS.
The highest applicable penalty wins. A previously reporting node with no tick
sample for five seconds incurs 40 points. Lowest total cost wins, ties use queue order.

On first claim, a better online subscriber gets a 50 ms opportunity to request
the lock. On release, Master chooses among queued requests. With live migration
enabled, player samples also trigger reevaluation of occupied chunks. Both peers
must support migration and subscribe to the chunk. The target must already be
waiting for ownership and improve cost by more than 4 points. Attempts are spaced
30 seconds apart while the owner and candidate remain registered. Open block
containers defer handoff. Master requires an acknowledged region save after
the request, a matching ticket within 10 seconds, and a fresh queue and write-barrier
check. The old owner remains queued. No new chunks are force-loaded.

### Licensing

All code is licensed under [GPLv3](LICENSE.txt) excluding MultiPaper-Master
which is licensed under [MIT](MultiPaper-Master/LICENSE.txt).

### Acknowledgements

MultiPaper includes optimisations from both
[Airplane](https://github.com/TECHNOVE/Airplane) and
[Pufferfish](https://github.com/pufferfish-gg/Pufferfish).

MultiPaper uses PaperMC's paperweight framework found
[here](https://github.com/PaperMC/paperweight).

