/**
 * <p><b>职责：</b>在隔离的特征放置环境中记录预测装饰，不直接修改真实客户端世界。
 * <p><b>依赖：</b>供预测生成内部调用，依赖 Minecraft 特征接口；不承担网络握手或 GPU 提交。
 * 第三方放置代码只经 PredictionLevelNoise 取得被预测生成器的随机状态，从不取得服务器或其区块源。
 * <p><b>线程：</b>由获得安全生成上下文的预测工作线程使用；不能透传真实可变 ClientLevel 给任意工作线程。
 * <p><b>生命周期：</b>每次放置持有自己的记录与上下文；结果按生成版本交接，失效时由调用方丢弃。
 */
package dev.xantha.vss.client.prediction.feature;
