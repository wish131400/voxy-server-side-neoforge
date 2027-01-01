/**
 * <p><b>职责：</b>预测需求、地形采样与缓存、Voxy 预测体素输出。内部 package-private 类型属于同一实现模块。
 * <p><b>依赖：</b>通过 api.ClientLodSession 查询网络会话，compat 提供 Voxy 实际覆盖；不得依赖 networking.client 实现包，包含连接身份、门面与适配器。
 * <p><b>线程：</b>客户端线程捕获可变世界和交接结果；工作线程计算安全快照；OpenGL 创建、上传、绘制和释放只在渲染线程。
 * <p><b>生命周期：</b>ClientPredictionState 管理维度会话，PredictionTileManager 管 CPU 场景/缓存，PredictionPlanningPipeline 管四通道准备任务，Voxy 管全部预测 GPU 资源，PredictionRenderer 只观察视角与帧事件；旧版本结果丢弃但须释放租约和暂存。
 * <p>PredictionLodSampler snapshots full-column support when a source opens. Only opted-in sources
 * get a separate cache namespace. The manager's capture cache uses that choice or built-in floating
 * terrain for both grid prefill and final overlays. Workers leave incomplete columns to the sampler.
 * <p>PredictionPerformanceMonitor 只观察上述计数与采样；客户端持有有界历史，后台服务提供不可变快照，不改变任务准入、并发、上传预算或画质。
 * <p>The prediction disk cache keeps commits and header probes on separate I/O lanes. Region compaction copies and verifies staged data on the maintenance lane. Publication rechecks the index and replaces the file under the region mutation lock only when no reader is pinned. The storage owns per-region retry deadlines and clears them on close; cancellation releases staged handles.
 * <p>The capture worker commits one chunk and its version handoff under the manager monitor, then
 * trims the sample cache outside it. Frames may reuse a published immutable snapshot. Rebuilding it,
 * admitting captures and draining the completion queue still require the manager monitor. A spent
 * frame budget leaves completions in the same queue for the next frame.
 */
package dev.xantha.vss.client.prediction;
