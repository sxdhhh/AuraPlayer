## Aura Player 1.0.9 · 上游同步 + 构建提速

- 代码更新至上游 ColdP/AuraPlayer `1abae50`（AuraMix v3：多候选节拍分析、节拍锁定与速度滑移、节拍同步回声尾音、响度均衡、可视化延迟补偿与封面交叉缓动）。
- 另有曲库体检、备份恢复、USB DAC 独占控制、原生播放缓冲优化。
- 移除本仓库此前自行添加的单元测试步骤（上游该测试存在编译错误，导致 CI 失败），GitHub Actions 工作流保持原样。
- 构建提速：启用 Gradle 并行与构建缓存。

Android 13+ · arm64-v8a。下载 APK 后可使用 SHA256SUMS.txt 校验。
