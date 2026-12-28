# 配置

[文档目录](../README.md)

- 服务端：`config/vss-server-config.json`
- 客户端：`config/vss-client-config.json`
- 本地服务器可通过 Voxy/Sodium 设置页调整；专用服务器可编辑 JSON 或使用 `/vss` 命令。

编辑文件前退出相应的游戏或服务器；直接编辑的文件没有热重载。支持的在线命令会立即保存配置。

## 线程分配和地形协同

新配置的 `performanceTier` 默认为 `low`（流畅优先），预测工作线程使用逻辑线程数的四分之一，至少 2 个且不超过可用数量。已有档位保留。16 线程机器上，流畅优先使用 4 个，均衡使用 8 个。此额度只管理 VSS 预测及共享并发的任务。选择 `custom` 时才读取 `predictionWorkerThreads`。

独立服务器默认开启地形协同（`enableTerrainHints`）。管理员可用 `/vss 协同 查看`、`/vss 协同 开启` 和 `/vss 协同 关闭`。关闭后客户端自行计算预览，真实区块生成、种子同步与缺失地形估算的独立开关会保留。关闭生成或关闭 `enableMissingTerrainHints` 时只能共享已有数据。

## 服务端默认值

| 配置 | 默认值 | 允许上限 |
| --- | ---: | ---: |
| 允许生成真实区块 LOD（`enableChunkGeneration`） | `true` | — |
| LOD 距离 | `128` 区块 | `2048` 区块 |
| 全服总带宽 | `8 Mbps` | `100 Mbps` |
| 发送队列数量 | `1024` 列 | `8192` |
| 发送队列内存 | `16 MiB` | `128 MiB` |
| 磁盘读取线程 | `4` | `16` |
| 单人游戏每玩家生成并发 | `2` | `128` |
| 单人生成范围（`singleplayerGenerationRadiusChunks`） | `16` 区块 | `2048` 区块 |
| 独立服务器每玩家生成并发 | `4` | `128` |
| 每玩家生成范围（`multiplayerGenerationRadiusChunks`） | `16` 区块 | `2048` 区块 |
| 全服生成并发 | `32` | `1024` |
| 脏列广播间隔 | `10` tick | `600` tick |

`enableChunkGeneration` 在单人、开放局域网和专用服务器均默认开启，只控制补生成缺失的真实区块及其 LOD。已有真实区块读取、同步和脏区块刷新继续工作，预测 LOD 独立控制。已有配置保留保存值；旧配置缺少该字段时默认开启。升级时会在配置目录保留迁移前的 `.bak` 备份。

单人游戏（含开放局域网）使用 `singleplayerGenerationConcurrencyLimit`，默认 `2`；独立服务器继续使用 `generationConcurrencyLimitPerPlayer`，默认 `4`。已有服务器自定义值保留；旧配置缺少单人字段时使用新默认值。这里控制真实区块自动生成，显式 `/vss chunky` 任务沿用自身额度，但也需要开启 `enableChunkGeneration`。

新版客户端与新版服务端之间，普通 LOD 读取共用一个动态请求窗口，优先补近处，空余名额可用于远处。服务端繁忙或请求超时时，客户端会减少在途请求。真实生成、缓存探测和脏列刷新各有独立额度。连接旧服时仍遵守旧服下发的分档限制。

升级时，旧的四个每 tick 请求设置会自动移除。近距 `0` 和各档正数不再需要设置。旧配置里明确设为 `0` 的中距、远距、超远距仍保持关闭，只有这种情况才保留 `legacyDisabledSyncBands`（中距 `1`、远距 `2`、超远距 `4`，多档相加）。要恢复全部距离，停服后删除该字段或设为 `0`，再重启。

全服总带宽由所有玩家共享。发送器逐玩家轮询；没有待发数据或已达到个人下载上限的玩家不会继续占用额度，剩余带宽会自动供其他玩家使用。单人游戏可独占完整的 `8 Mbps`。

默认在每位玩家周围 16 区块内自动补生成真实区块。范围按 X、Z 两轴分别计算，包含最外一圈。调至 2048（不限）后可在整个同步范围内补生成。范围越大，需要生成的新区块可能越多。范围外仍可读取同步距离内已有的区块，缺失区域可由预测 LOD 显示。手动 `/vss chunky` 预生成不受影响。

单人玩家和局域网房主使用“单人生成范围”。局域网访客和独立服务器玩家使用服务端的“每玩家生成范围”。在 Sodium 的“自动生成范围”组中可分别调整两个滑条，访客只能查看。滑条在小范围内刻度更密，未移动时保留原值。未安装 Sodium 时可在本地服务端设置页输入 16 到 2048 之间的整数。

权限等级 2 及以上的管理员可用 `/vss generation set_radius <区块数>` 调整独立服务器的每玩家范围。内置服务器上该命令调整房主自己的范围，局域网访客不能使用。设置保存后立即生效，已开始的任务会继续完成。

独立服务器可为主世界的部分远景预览提供地形采样。紧急任务、等待超时或没有其他工作时由客户端自行计算。真实数据始终优先。

## 客户端默认值

下表的距离使用设置页显示的区块单位。为兼容旧配置，`predictionDistanceBlocks` 与 `predictionExactDistanceBlocks` 的 JSON 键名保留，文件保存值为表中区块数乘以 16；设置页会自动换算。

| 配置 | 默认值 | 含义 |
| --- | ---: | --- |
| `receiveServerLods` | `true` | 接收服务端 LOD |
| `lodDistanceChunks` | `0` | 自动使用服务端上限；超过 Voxy 设置时扩展渲染范围 |
| `desiredBandwidthKbps` | `0` | 不设个人下载上限，仍受全服总带宽限制 |
| `offThreadSectionProcessing` | `true` | 在线程外解码和处理收到的列 |
| `enableXaeroMapBridge` | `true` | 将服务端真实远景写入 Xaero 世界地图；预测转地图暂时停用 |
| `enablePrediction` | `true` | 开启种子驱动的预测采样，由 Voxy 统一渲染 |
| `predictionDistanceBlocks` | `512` 区块 | 预测半径，上限 `2048` 区块，独立于真实列同步距离 |
| `predictionFarDecorations` | `true` | 支持快速模板且近场真实预加载生效时，预测植被只使用模板，不再补算精确放置 |
| `predictionExactDistanceBlocks` | `64` 区块 | 混合模式下的精算半径，提前 16 区块细化；全程快速模板模式不使用此值 |
| `predictionSpyglassLoading` | `true` | 允许望远镜额外加载远处精细地形、植被与建筑 |
| `rememberTerrain` | `true` | 本地压缩保存预测地形与地表内容，允许释放闲置细节 |

默认预测半径为 512 区块。开启远区模板装饰、世界支持模板且近场真实预加载生效时，模板植被会保留到真实区块接管，无需再精算一次树木位置。使用混合模式时，默认在 64 区块内精算，提前 16 区块开始细化。关闭模板则使用原有精算路径。模板位置与形态可能和真实结果不同。已经迁移过的手动开关及自定义距离会保留。

VSS 真实远景和预测远景的距离设置统一使用区块，最大半径均为 2048 区块。旧配置中超出上限的值会在加载时自动收紧并保存，客户端的 0 仍表示使用服务端上限。渲染范围取 Voxy 自身设置、VSS 当前协商有效范围和已启用预测范围中的最大值；例如 Voxy 1024 区块、VSS 有效范围 2048 区块时，渲染器按 2048 区块工作。服务端协商上限仍然生效。

进入世界后可执行 `/vssclient stats details`：`profile` 表示世界生成快照是否完成解码，`tiles`、`pending`、`failed` 表示预测瓦片与队列状态，`voxelBytes` 表示保留的预测体素数据量。渲染后端固定为 Voxy；GPU 网格、上传、遮挡与绘制状态由 Voxy 管理。VSS 性能记录只提供自身 CPU 工作、队列和发布开销，不把缺失的 Voxy GPU 计时当作零开销。

`surface` 诊断包含地表候选与完成状态、实际生成块数、发布块数和跳过的 feature/结构数。预测设置不再提供植被、地表建筑和独立细化距离配置，旧字段被忽略并在保存时移除。完整植被与建筑保持启用，最终构网、LOD、遮挡和绘制由 Voxy 处理。关闭望远镜远处加载后仍可缩放观看已有远景，并暂停望远镜作用下的新预测采样；已有数据与普通排队工作仍可继续使用。

服务端的 `enablePredictionSync` 控制是否发送 `worldgen_profile`。客户端可用 `/vssclient stats details` 查看 `profile`、`tiles`、`pending` 和当前 exact/预测会话状态；地形后端诊断会显示当前 Rust 算法标识或 Java。

预测总开关与暂停加载的区别见 [预测与远景](prediction.md)，缓存位置见 [缓存与排错](cache-and-troubleshooting.md)。

## 航空学与 Sable 远景（NeoForge 1.21.1）

航空学载具由 Sable 原生同步结构和运动。已检查的 Sable 1.x 和 2.x 版本默认按三维距离追踪 320 格，实际以服务端的 `sub_level_tracking_range` 和追踪名单为准。VSS 只为尚未被 Sable 同步的观察者补充远景，不会扩大原生追踪范围或强制加载区块。观察者和驾驶员可以同时看到不同精度的同一架飞机。

安装时按航空学自身的依赖要求搭配版本。例如航空学 1.0.2 可配 Sable 1.0.4 和 Create 6.0.9，航空学 1.3.x 需要 Sable 2.x 和 Create 6.0.10 起的兼容版本。VSS 会自动选择可用的座位查询接口，无需手动切换兼容模式。

服务端开启 `farDynamicSyncEnabled` 和 `farSableSyncEnabled`，客户端开启 `farDynamicRendering`。三项默认开启。双方都支持精细结构时，进入 768 格范围后，VSS 可按客户端资源包绘制机身方块、木制和安山岩螺旋桨、轴承带动的方块、普通齿轮和传动轴。开启 `farPlayerSyncEnabled` 后，远景玩家可以跟随载具座位移动。

离开 Sable 原生追踪范围时，VSS 会分段补齐机身，交接时可能短暂闪烁。从近处向外移动时，超过 832 格才切回色块，避免在边界来回切换。旧客户端、过密的结构分段或渲染预算不足时会使用简化显示。每架载具最多同步 32 个运动部件和 16 个玩家座位。智能桨的桨叶和变距动画、特殊方块实体及嵌套机械结构的显示可能与近处不同。

管理员可以通过 `/vss dynamic stats` 检查 `shipMeshes` 和 `shipSpins`。两者分别累计发出的精细结构分段和旋转部件采样次数。转动时通常只增加后者，计数本身不能证明观察者已经看到动画。

## 卓越前线远景

服务端开启 `farDynamicSyncEnabled`、`farSuperbWarfareSyncEnabled` 和 `farVehicleSyncEnabled`，客户端开启 `farDynamicRendering` 后，支持复用的双端会自动按观察者确认卓越的载具和导弹数据。卓越只同步数据时，VSS 负责显示载具。卓越也负责远景绘制时，VSS 补充轮角和旋翼角。没有实际轮角输入的空车按前后位移估算滚动，侧滑和原地转向可能与真实驾驶有差别。

卓越未发送目标或确认超时后，VSS 会恢复完整更新。弹道亮点由 `farProjectileSyncEnabled` 控制，导弹还受 `farMissileSyncEnabled` 控制。关闭 VSS 弹道不会关闭卓越自身的模型。

管理员运行 `/vss dynamic stats` 可查看累计计数。`vehicleUpdates` 表示完整载具更新，`motionUpdates` 表示单独的轮角和旋翼角更新，`reusedVehicles` 与 `reusedMissiles` 表示复用检查命中的次数。静止目标也会参与检查，因此这两个计数无法直接换算为节省的包数。`estimatedBytes` 是 VSS 动态下行预算估算，未计入卓越同步和客户端发回的确认。
