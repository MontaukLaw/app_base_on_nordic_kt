# 鞋垫回弹补偿

这是 Android 应用使用的 256 路 Kotlin 算法和 JUnit 测试。单点基线跟随参考 [tactile_core 的移植说明](https://github.com/MontaukLaw/tactile_core/blob/6425828fb6571ad703d54c4771e1d30bcda4335e/PORTING.md)，多点卸载和反向回弹识别在鞋垫端单独实现。此分支仅同步算法，未包含蓝牙采集、热图界面或实测数据。

## 接入

每次连接或重新校准时创建一个引擎，在同一线程按采样顺序处理。启动后的前两秒保持空载。用设备的序号差和采样率累计秒数，避免用蓝牙批量回调的间隔估计压力变化。

```kotlin
val neighbors = FootNeighborhood.fromPixels(xPixels, yPixels)
val engine = TactileCoreEngine(fps = 14.0, neighborhood = neighbors)

// 每个采样帧调用一次，gains 为该帧的不可变 ChannelGains 快照。
val result = engine.process(raw, sampleSeconds, gap, gains.disabled)
val signal = FloatArray(256) { i ->
    if (result.valid[i] && i !in gains.disabled) result.signal[i] * gains[i] else 0f
}
```

传入按通道编号排列的 256 个像素坐标。每点按实际距离选择最近 12 个邻点。缺少坐标时传入 null，仅运行单点算法。Raw 保留原值，输入数组在结果使用期间不能重复写入。k 默认 1，k 为 0 的通道不投票，消费者也应将其标为无效。若已有输出缩放步骤，勿重复乘 k。

## 卸载和反向回升

1. 多点重压后，至少 8 路同时下降、强信号点数及信号总量显著缩小时，开始观察卸载。前 90 秒内的有效卸载记录可以用于后续判断。记录到期不会撤销已确定的补偿。
2. 卸载后第一帧有 4 路以上同时上跳时继续输出，观察约 0.3 秒，14 Hz 时为 5 帧。再次成组上升、断帧或重新加载会取消尚未确认的扣除。
3. 先找至少两个重压后仍在衰减的点。候选点自身需要有历史残留、加载时下陷、卸载后回升的证据，还需至少两个同步返回的邻点和两个安静邻点。初次补偿取历史上限的 60%，不能由本次复按抬高上限。
4. 若回升后的基线仍偏高，重新按压只扣除已存在的偏移。慢速越过动态基线时，保留部分相对空载零点的实测差值，上限 120 counts，半衰期 3 秒。明显下降、回到零点附近或断帧会取消保护。这部分输出不参与基线和邻点计算。

急速复按正好落在卸载帧时，首帧可能仍判为卸载。轻压和自然回弹叠加时，幅值可能偏高或偏低。评价回弹时应区分低于显示阈值、Signal 归零和传感器物理恢复。测试应同时比较同一 Raw 的有压与空载对照，检查保持期间是否归零。

## 测试

在包含本模块的 Kotlin BLE 工程根目录执行 `./gradlew :demo01:testNativeDebugUnitTest --tests "com.wulala.demo01.foot.*"`。用例覆盖通道排列、历史过期、平台轻压、复按、断帧、屏蔽通道和系数恢复。
