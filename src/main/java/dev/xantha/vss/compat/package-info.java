/**
 * <p><b>职责：</b>可选模组接入、Voxy 摄取/上传跟踪、实际节点覆盖与严格交接。
 * <p><b>依赖：</b>外部版本差异在此收口；网络会话通过 ClientLodSession 查询，禁止反向依赖客户端网络实现。部分服务端兼容工具必须保持专服可加载。
 * <p><b>线程：</b>节点/摄取回调可能来自 Voxy 工作线程；覆盖查询在客户端/渲染线程按快照和同步规则进行。
 * <p><b>生命周期：</b>真实已上传覆盖是边界证据，排队或请求完成不是；重置、移除和资源重载必须撤销旧证据，可选能力未知时保留回退。
 * <p>The client tick clears the unload marker when it sees an active replacement level.
 * Closing a Voxy context clears the weak owner shared by its mesh stamps.
 * Composition serializes per section token, separately from the short synchronized neighbor proofs.
 * Frame submission claims the update slot without the context monitor. The worker checks for closure
 * before accessing the renderer and returns the slot under the lifecycle monitor. A close with a
 * scheduled batch leaves the world reference for that batch to release.
 * <p>One daemon thread writes the coverage proof journals; closing a Voxy storage waits until its proofs are written.
 */
package dev.xantha.vss.compat;
