# 完整基础区块对照

这个探针只测 `rawChunk`，不是远景 `previewPoints`。它从独立 JVM 调用指定本机库，避免同名 JNI 绑定、世界句柄和缓存跨版本共享。只加载可信的本机库。需要 JDK 21 和包含方块、群系、颜色表的完整世界生成文档。不要把探针加入游戏的 classpath。

从仓库根目录准备原版主世界（PowerShell）：

```powershell
mkdir tmp/raw-check
javac -d tmp/raw-check tools/performance/raw-chunk/RustWorldgenBackend.java
python -c "import json,pathlib; read=lambda s:json.loads(pathlib.Path('tools/rust/vss-native-core/tests/fixtures/worldgen/'+s+'.json').read_bytes()); d=read('overworld'); d.update(block_definitions=read('blocks'),biomes=read('biomes'),grass_colormap=read('grass'),foliage_colormap=read('foliage')); pathlib.Path('tmp/raw-check/world.json').write_text(json.dumps(d),encoding='utf-8')"
```

将两次构建的对应平台本机库放在不同的目录中。例子使用 Windows，`384` 必须等于文档的 `settings.noise.height`，不是维度建筑高度。可在同一命令后继续追加「文档、高度、种子」三元组。

```powershell
foreach ($version in 'old','new','new','old') {
    java -cp tmp/raw-check dev.xantha.vss.client.prediction.RustWorldgenBackend "tmp/raw-check/$version/vss_native_core.dll" 96 tmp/raw-check/world.json 384 20261220
    if ($LASTEXITCODE) { throw 'rawChunk failed' }
}
```

每组新建世界，预热 6 个区块，依次测量近、远和负坐标。输出顺序是文件名、种子、区块数、每区块平均线程 CPU 毫秒、平均墙钟毫秒、墙钟 P95 毫秒、整批输出 SHA256。计时不含建世界、摘要和写文件。线程 CPU 时钟在部分系统上粒度较粗；不要据少量区块推断微小差异。对比摘要前确保双方使用相同的文档、种子、坐标及调色板。

如需逐字节核对，在 `java` 后分别添加 `"-Ddump=tmp/raw-check/old.bin"` 和 `"-Ddump=tmp/raw-check/new.bin"` 各跑一次，目标文件必须不存在。然后运行 `python -c "import filecmp; assert filecmp.cmp('tmp/raw-check/old.bin','tmp/raw-check/new.bin',shallow=False)"`。每个区块包含 `256 × height` 个小端 32 位状态 ID，索引顺序为 X、Z、从底部开始的 Y。结果不含后续 Java 群系填充、地表规则、装饰、网格和渲染，不能当作实际服务器生成或 FPS 的提速比例。
